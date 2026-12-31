import Db.given
import com.augustnagro.magnum.*
import com.augustnagro.magnum.pg.PgCodec.given
import com.augustnagro.magnum.ziomagnum.*
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{ArtifactId, GroupArtifact, GroupArtifactVersion, GroupId, GroupIdNotFoundError, GroupIdOrArtifactIdNotFoundError, MavenCentralRepo, Version}
import zio.*
import zio.concurrent.ConcurrentMap
import zio.http.Header

import java.time.{OffsetDateTime, ZoneOffset}
import javax.sql.DataSource

/**
 * A Postgres cache in front of Maven Central (schema: `V2__maven_cache.sql`), so
 * most requests answer in milliseconds and repo1 sees at most a conditional
 * revalidation per artifact per hour:
 *
 *  - '''Versions''' (`maven-metadata.xml`): served from Postgres; a row older than
 *    [[metadataTtl]] (or [[fallbackTtl]] when the GCS mirror served it) is served
 *    and refreshed in the background with a conditional request. A row older than
 *    [[metadataMaxStale]] is refreshed before answering instead (#277). A version
 *    the row doesn't list refreshes it at once, at most every [[unknownVersionRefresh]].
 *  - '''Group listings''': the same, with [[listingTtl]] and [[unknownArtifactRefresh]].
 *  - '''Not found''': only repo1's answer (the library fails with a temporary error
 *    otherwise), kept for [[notFoundTtl]], or [[malformedTtl]] for coordinates Maven
 *    Central can't parse. A missing javadoc / sources jar is kept for
 *    [[missingJarTtl]] when its version is published, else [[notFoundTtl]].
 *
 * One refresh per key runs at a time. If Postgres is unavailable, lookups go to
 * Maven Central directly (logged). A stale row is served when Maven Central
 * can't be reached.
 */
case class MavenCache(dataSource: DataSource, refreshing: ConcurrentMap[String, Promise[Nothing, Unit]], health: Db.Health)

object MavenCache:

  val metadataTtl: Duration           = 1.hour
  val fallbackTtl: Duration           = 10.minutes
  /**
   * The oldest versions row still served while it revalidates in the background.
   * A row is refreshed only when read, so a rarely read artifact's row can be days
   * old: served stale, its first read after a release answered the old latest
   * version (#277: `includePreReleases=true` said koog 1.3.0 a day after 1.4.0,
   * because that request came first and the next one got the refreshed row).
   */
  val metadataMaxStale: Duration      = 6.hours
  val listingTtl: Duration            = 24.hours
  val unknownVersionRefresh: Duration = 5.minutes
  val unknownArtifactRefresh: Duration = 10.minutes
  val notFoundTtl: Duration           = 1.hour
  val malformedTtl: Duration          = 1.day
  val missingJarTtl: Duration         = 7.days
  /** Rows not read for this long are pruned. */
  val unusedFor: Duration             = 30.days

  /** Maven Central couldn't be reached, and nothing usable is cached. */
  case class Unavailable(reason: String)

  type VersionsError = GroupIdOrArtifactIdNotFoundError | Unavailable
  type ArtifactsError = GroupIdNotFoundError | Unavailable

  val layer: ZLayer[DataSource, Nothing, MavenCache] =
    ZLayer.fromZIO:
      for
        ds         <- ZIO.service[DataSource]
        refreshing <- ConcurrentMap.empty[String, Promise[Nothing, Unit]]
        health     <- Db.Health.make("maven-cache")
      yield MavenCache(ds, refreshing, health)

  private case class MetadataRow(versions: Vector[String], etag: Option[String], lastModified: Option[OffsetDateTime], fromFallback: Boolean, fetchedAt: OffsetDateTime) derives DbCodec
  private case class ListingRow(artifactIds: Vector[String], fromFallback: Boolean, fetchedAt: OffsetDateTime) derives DbCodec

  /** A cached value and how old it is. */
  private case class Cached[A](value: A, age: Duration, fromFallback: Boolean)

  // ---- Coordinates Maven Central can't parse (#270): kept as "not found" for longer. ----

  def looksMalformed(s: String): Boolean =
    s.length > 300 || s.exists(c => c.isControl || c == '\uFFFD')

  /** Postgres `text` can't hold NUL, so such keys skip the cache and go to Maven Central. */
  private def storable(parts: Any*): Boolean = !parts.exists(_.toString.contains('\u0000'))

  // ---- Versions ----

  /** An artifact's versions, newest first. */
  def versions(ga: GroupArtifact): ZIO[MavenCache & MavenCentralRepo, VersionsError, Seq[Version]] =
    cachedVersions(ga, None)

  /**
   * An artifact's versions, refreshed at once if they don't include `version`
   * and haven't been fetched in the last [[unknownVersionRefresh]]: a version
   * released after the cached copy shows up the first time someone asks for it.
   */
  def versionsIncluding(ga: GroupArtifact, version: Version): ZIO[MavenCache & MavenCentralRepo, VersionsError, Seq[Version]] =
    cachedVersions(ga, Some(version))

  /** The latest release (or version of any kind, with `includePreReleases`). */
  def latest(ga: GroupArtifact, includePreReleases: Boolean = false): ZIO[MavenCache & MavenCentralRepo, Extractor.LatestError, Version] =
    versionsForLatest(ga)
      .flatMap(vs => ZIO.fromOption(MavenCentral.latestOf(vs, includePreReleases)).orElseFail(Extractor.LatestNotFound(ga)))

  private def versionsForLatest(ga: GroupArtifact): ZIO[MavenCache & MavenCentralRepo, GroupIdOrArtifactIdNotFoundError | Extractor.LatestUnavailable, Seq[Version]] =
    versions(ga).mapError:
      case e: GroupIdOrArtifactIdNotFoundError => e
      case Unavailable(reason)                 => Extractor.LatestUnavailable(ga, reason)

  /** A version prefix matched nothing: `ga` has versions, none of them in that line. */
  case class NoVersionWithPrefix(ga: GroupArtifact, prefix: String, newest: Option[Version])

  /**
   * Whether `version` is in the line `prefix` names (#287): it starts with the prefix, and a prefix
   * ending in a digit ends a number, so `3.9` matches `3.9.0` and `3.9-RC1` but not `3.90.0`.
   */
  def inLine(prefix: String)(version: Version): Boolean =
    val v = version.toString
    v.startsWith(prefix) && (prefix.isEmpty || !prefix.last.isDigit || v.length == prefix.length || !v.charAt(prefix.length).isDigit)

  /**
   * The latest release (or version of any kind, with `includePreReleases`) in the line `prefix`
   * names, e.g. `3.9.` for the newest Scala 3.9 patch. A blank prefix means every version.
   */
  def latestInLine(ga: GroupArtifact, includePreReleases: Boolean, prefix: String): ZIO[MavenCache & MavenCentralRepo, Extractor.LatestError | NoVersionWithPrefix, Version] =
    val trimmed = prefix.trim
    if trimmed.isEmpty then latest(ga, includePreReleases)
    else
      versionsForLatest(ga).flatMap: vs =>
        ZIO.fromOption(MavenCentral.latestOf(vs.filter(inLine(trimmed)), includePreReleases))
          .orElseFail(NoVersionWithPrefix(ga, trimmed, MavenCentral.latestOf(vs, includePreReleases)))

  private def gaKey(ga: GroupArtifact): String = s"${ga.groupId}:${ga.artifactId}"

  private def cachedVersions(ga: GroupArtifact, wanted: Option[Version]): ZIO[MavenCache & MavenCentralRepo, VersionsError, Seq[Version]] =
    if !storable(ga.groupId, ga.artifactId) then uncachedVersions(ga)
    else
      isNotFound("artifact", gaKey(ga)).flatMap: missing =>
        if missing then ZIO.fail(GroupIdOrArtifactIdNotFoundError(ga.groupId, ga.artifactId))
        else
          readMetadata(ga).flatMap:
            case None => fetchVersions(ga, None)
            case Some(cached) =>
              val versions = cached.value.versions.map(Version(_))
              val ttl = if cached.fromFallback then fallbackTtl else metadataTtl
              val unknown = wanted.exists(v => !versions.contains(v)) && cached.age > unknownVersionRefresh
              if unknown || cached.age > metadataMaxStale then fetchVersions(ga, Some(cached.value)).orElseSucceed(versions)
              else refreshInBackground(s"metadata $ga", fetchVersions(ga, Some(cached.value)).unit).when(cached.age > ttl).as(versions)

  private def uncachedVersions(ga: GroupArtifact): ZIO[MavenCentralRepo, VersionsError, Seq[Version]] =
    MavenCentral.mavenMetadata(ga.groupId, ga.artifactId).map(m => MavenCentral.versionsOf(m.value)).catchAll:
      case e: GroupIdOrArtifactIdNotFoundError => ZIO.fail(e)
      case t: Throwable                        => ZIO.fail(Unavailable(Option(t.getMessage).getOrElse(t.getClass.getSimpleName.nn)))

  /** Fetches (or revalidates) from Maven Central and stores the result; one at a time per artifact. */
  private def fetchVersions(ga: GroupArtifact, cached: Option[MetadataRow]): ZIO[MavenCache & MavenCentralRepo, VersionsError, Seq[Version]] =
    val etag = cached.flatMap(_.etag).flatMap(e => Header.ETag.parse(e).toOption)
    val lastModified = cached.flatMap(_.lastModified).map(_.atZoneSameInstant(ZoneOffset.UTC).nn)
    MavenCentral.mavenMetadataIfModified(ga.groupId, ga.artifactId, etag, lastModified)
      .foldZIO(
        {
          case e: GroupIdOrArtifactIdNotFoundError =>
            val ttl = if looksMalformed(ga.groupId.toString) || looksMalformed(ga.artifactId.toString) then malformedTtl else notFoundTtl
            recordNotFound("artifact", gaKey(ga), ttl) *> deleteMetadata(ga) *> ZIO.fail(e)
          case t: Throwable =>
            // Maven Central can't be reached: serve what's cached, however old.
            cached.fold(ZIO.fail(Unavailable(Option(t.getMessage).getOrElse(t.getClass.getSimpleName.nn))))(row => ZIO.succeed(row.versions.map(Version(_))))
        },
        {
          case None =>
            touchMetadata(ga).as(cached.fold(Seq.empty[Version])(_.versions.map(Version(_))))
          case Some(meta) =>
            val versions = MavenCentral.versionsOf(meta.value)
            val fromFallback = !meta.servedBy.exists(_.encode.startsWith(MavenCentral.primaryUri.encode))
            writeMetadata(ga, versions, meta.maybeEtag.map(_.renderedValue), meta.maybeLastModified.map(_.toOffsetDateTime.nn), fromFallback).as(versions)
        },
      )

  // ---- Group listings ----

  /** A groupId's artifactIds. */
  def artifacts(groupId: GroupId): ZIO[MavenCache & MavenCentralRepo, ArtifactsError, Seq[ArtifactId]] =
    cachedArtifacts(groupId, None)

  /** A groupId's artifactIds, refreshed at once if they don't include `artifactId` (at most every [[unknownArtifactRefresh]]). */
  def artifactsIncluding(groupId: GroupId, artifactId: ArtifactId): ZIO[MavenCache & MavenCentralRepo, ArtifactsError, Seq[ArtifactId]] =
    cachedArtifacts(groupId, Some(artifactId))

  private def cachedArtifacts(groupId: GroupId, wanted: Option[ArtifactId]): ZIO[MavenCache & MavenCentralRepo, ArtifactsError, Seq[ArtifactId]] =
    if !storable(groupId) then
      MavenCentral.searchArtifacts(groupId).map(_.value).catchAll:
        case e: GroupIdNotFoundError => ZIO.fail(e)
        case t: Throwable            => ZIO.fail(Unavailable(Option(t.getMessage).getOrElse(t.getClass.getSimpleName.nn)))
    else
      isNotFound("group", groupId.toString).flatMap: missing =>
        if missing then ZIO.fail(GroupIdNotFoundError(groupId))
        else
          readListing(groupId).flatMap:
            case None => fetchArtifacts(groupId, None)
            case Some(cached) =>
              val ids = cached.value.artifactIds.map(ArtifactId(_))
              val ttl = if cached.fromFallback then fallbackTtl else listingTtl
              val unknown = wanted.exists(a => !ids.contains(a)) && cached.age > unknownArtifactRefresh
              if unknown then fetchArtifacts(groupId, Some(cached.value)).orElseSucceed(ids)
              else refreshInBackground(s"listing $groupId", fetchArtifacts(groupId, Some(cached.value)).unit).when(cached.age > ttl).as(ids)

  private def fetchArtifacts(groupId: GroupId, cached: Option[ListingRow]): ZIO[MavenCache & MavenCentralRepo, ArtifactsError, Seq[ArtifactId]] =
    MavenCentral.searchArtifacts(groupId).foldZIO(
      {
        case e: GroupIdNotFoundError =>
          val ttl = if looksMalformed(groupId.toString) then malformedTtl else notFoundTtl
          recordNotFound("group", groupId.toString, ttl) *> deleteListing(groupId) *> ZIO.fail(e)
        case t: Throwable =>
          cached.fold(ZIO.fail(Unavailable(Option(t.getMessage).getOrElse(t.getClass.getSimpleName.nn))))(row => ZIO.succeed(row.artifactIds.map(ArtifactId(_))))
      },
      listing =>
        val fromFallback = !listing.servedBy.exists(_.encode.startsWith(MavenCentral.primaryUri.encode))
        writeListing(groupId, listing.value, fromFallback).as(listing.value),
    )

  // ---- Whether a lookup would wait on Maven Central (for the guard) ----

  /** Where a versions or listing lookup would get its answer, without making it. */
  enum Lookup derives CanEqual:
    /** Postgres has versions (or a listing) it would serve. */
    case Found
    /** Postgres remembers repo1's "not found" (or an artifact with no versions). */
    case NotFound
    /** Nothing usable is cached: the lookup waits on Maven Central. */
    case Upstream

  /**
   * What [[versions]] would do for `ga`: a row it refreshes before answering (older than
   * [[metadataMaxStale]]) is `Upstream`, one it serves and refreshes in the background isn't.
   * If Postgres can't be asked, the lookup would go to Maven Central, so that's `Upstream` too.
   */
  def versionsLookup(ga: GroupArtifact): ZIO[MavenCache, Nothing, Lookup] =
    if !storable(ga.groupId, ga.artifactId) then ZIO.succeed(Lookup.Upstream)
    else
      val maxStale = metadataMaxStale.toSeconds
      isNotFound("artifact", gaKey(ga)).flatMap: missing =>
        if missing then ZIO.succeed(Lookup.NotFound)
        else
          withDb("read", Option.empty[Boolean]):
            sql"""select cardinality(versions) > 0 from artifact_metadata
                  where group_id = ${ga.groupId.toString} and artifact_id = ${ga.artifactId.toString}
                    and fetched_at > now() - make_interval(secs => $maxStale)""".zQuery[Boolean].map(_.headOption)
          .map:
            case Some(true)  => Lookup.Found
            case Some(false) => Lookup.NotFound
            case None        => Lookup.Upstream

  /**
   * What [[artifacts]] (or, with `wanted`, [[artifactsIncluding]]) would do for `groupId`: a
   * listing that doesn't name `wanted` and is older than [[unknownArtifactRefresh]] is refreshed
   * before answering, so it's `Upstream`.
   */
  def listingLookup(groupId: GroupId, wanted: Option[ArtifactId]): ZIO[MavenCache, Nothing, Lookup] =
    if !storable(groupId) then ZIO.succeed(Lookup.Upstream)
    else
      isNotFound("group", groupId.toString).flatMap: missing =>
        if missing then ZIO.succeed(Lookup.NotFound)
        else
          withDb("read", false):
            wanted match
              case None =>
                sql"""select 1 from group_listing where group_id = ${groupId.toString}""".zQuery[Int].map(_.nonEmpty)
              case Some(artifactId) =>
                val refresh = unknownArtifactRefresh.toSeconds
                sql"""select 1 from group_listing where group_id = ${groupId.toString}
                        and (${artifactId.toString} = any(artifact_ids) or fetched_at > now() - make_interval(secs => $refresh))""".zQuery[Int].map(_.nonEmpty)
          .map(cached => if cached then Lookup.Found else Lookup.Upstream)

  // ---- Missing jars ----

  /** Whether repo1 recently said this version has no `classifier` jar. */
  def isMissingJar(classifier: String, gav: GroupArtifactVersion): ZIO[MavenCache, Nothing, Boolean] =
    if storable(gav) then isNotFound(classifier, gav.toString) else ZIO.succeed(false)

  /** Remembers that repo1 has no `classifier` jar for this version: for [[missingJarTtl]] when the version is published, else [[notFoundTtl]]. */
  def recordMissingJar(classifier: String, gav: GroupArtifactVersion): ZIO[MavenCache, Nothing, Unit] =
    if !storable(gav) then ZIO.unit
    else
      readMetadata(gav.noVersion).flatMap: cached =>
        val published = cached.exists(_.value.versions.contains(gav.version.toString))
        recordNotFound(classifier, gav.toString, if published then missingJarTtl else notFoundTtl)

  // ---- Background refresh: one per key ----

  private def refreshInBackground(key: String, refresh: ZIO[MavenCache & MavenCentralRepo, Any, Unit]): ZIO[MavenCache & MavenCentralRepo, Nothing, Unit] =
    for
      cache   <- ZIO.service[MavenCache]
      promise <- Promise.make[Nothing, Unit]
      running <- cache.refreshing.putIfAbsent(key, promise)
      _       <- refresh.ignoreLogged
                   .ensuring(cache.refreshing.remove(key) *> promise.succeed(()))
                   .forkDaemon
                   .when(running.isEmpty)
    yield ()

  // ---- Postgres ----

  /** Runs a query through the store's [[Db.Health]]: `read` is a read, everything else writes. A
   *  failure is logged ([[Db.logQueryFailure]]) and answers `fallback`. */
  private def withDb[A](what: String, fallback: => A)(f: DataSource ?=> Task[A]): ZIO[MavenCache, Nothing, A] =
    val access = if what == "read" then Db.Access.Read else Db.Access.Write
    ZIO.serviceWithZIO[MavenCache](cache => cache.health(access)(f(using cache.dataSource)))
      .catchAllCause: cause =>
        Db.logQueryFailure(s"Maven cache $what failed", cause).as(fallback)

  private def age(at: OffsetDateTime): UIO[Duration] =
    Clock.instant.map(now => Duration.fromInterval(at.toInstant.nn, now))

  private def readMetadata(ga: GroupArtifact): ZIO[MavenCache, Nothing, Option[Cached[MetadataRow]]] =
    for
      row    <- withDb("read", Option.empty[MetadataRow]):
                  sql"""select versions, etag, last_modified, from_fallback, fetched_at from artifact_metadata
                        where group_id = ${ga.groupId.toString} and artifact_id = ${ga.artifactId.toString}""".zQuery[MetadataRow].map(_.headOption)
      _      <- ZIO.foreachDiscard(row)(_ => touchAccessed(ga))
      cached <- ZIO.foreach(row)(r => age(r.fetchedAt).map(Cached(r, _, r.fromFallback)))
    yield cached

  private def writeMetadata(ga: GroupArtifact, versions: Seq[Version], etag: Option[String], lastModified: Option[OffsetDateTime], fromFallback: Boolean): ZIO[MavenCache, Nothing, Unit] =
    val vs = versions.map(_.toString).toVector
    withDb("write", ()):
      sql"""insert into artifact_metadata (group_id, artifact_id, versions, etag, last_modified, from_fallback, fetched_at)
            values (${ga.groupId.toString}, ${ga.artifactId.toString}, $vs, $etag, $lastModified, $fromFallback, now())
            on conflict (group_id, artifact_id) do update set versions = excluded.versions, etag = excluded.etag,
              last_modified = excluded.last_modified, from_fallback = excluded.from_fallback, fetched_at = now()""".zUpdate.unit

  private def touchMetadata(ga: GroupArtifact): ZIO[MavenCache, Nothing, Unit] =
    withDb("touch", ()):
      sql"""update artifact_metadata set fetched_at = now()
            where group_id = ${ga.groupId.toString} and artifact_id = ${ga.artifactId.toString}""".zUpdate.unit

  private def deleteMetadata(ga: GroupArtifact): ZIO[MavenCache, Nothing, Unit] =
    withDb("delete", ()):
      sql"""delete from artifact_metadata where group_id = ${ga.groupId.toString} and artifact_id = ${ga.artifactId.toString}""".zUpdate.unit

  /** Marks a row read, at most once a day (so a hot row doesn't write on every read). */
  private def touchAccessed(ga: GroupArtifact): ZIO[MavenCache, Nothing, Unit] =
    withDb("touch", ()):
      sql"""update artifact_metadata set accessed_at = now()
            where group_id = ${ga.groupId.toString} and artifact_id = ${ga.artifactId.toString}
              and accessed_at < now() - interval '1 day'""".zUpdate.unit

  private def readListing(groupId: GroupId): ZIO[MavenCache, Nothing, Option[Cached[ListingRow]]] =
    for
      row    <- withDb("read", Option.empty[ListingRow]):
                  sql"""select artifact_ids, from_fallback, fetched_at from group_listing where group_id = ${groupId.toString}""".zQuery[ListingRow].map(_.headOption)
      _      <- ZIO.foreachDiscard(row)(_ => touchListing(groupId))
      cached <- ZIO.foreach(row)(r => age(r.fetchedAt).map(Cached(r, _, r.fromFallback)))
    yield cached

  /** Marks a listing read, at most once a day. */
  private def touchListing(groupId: GroupId): ZIO[MavenCache, Nothing, Unit] =
    withDb("touch", ()):
      sql"""update group_listing set accessed_at = now()
            where group_id = ${groupId.toString} and accessed_at < now() - interval '1 day'""".zUpdate.unit

  private def writeListing(groupId: GroupId, artifactIds: Seq[ArtifactId], fromFallback: Boolean): ZIO[MavenCache, Nothing, Unit] =
    val ids = artifactIds.map(_.toString).toVector
    withDb("write", ()):
      sql"""insert into group_listing (group_id, artifact_ids, from_fallback, fetched_at)
            values (${groupId.toString}, $ids, $fromFallback, now())
            on conflict (group_id) do update set artifact_ids = excluded.artifact_ids, from_fallback = excluded.from_fallback, fetched_at = now()""".zUpdate.unit

  private def deleteListing(groupId: GroupId): ZIO[MavenCache, Nothing, Unit] =
    withDb("delete", ()):
      sql"""delete from group_listing where group_id = ${groupId.toString}""".zUpdate.unit

  private def isNotFound(kind: String, key: String): ZIO[MavenCache, Nothing, Boolean] =
    withDb("read", false):
      sql"""select 1 from not_found where kind = $kind and key = $key and expires_at > now()""".zQuery[Int].map(_.nonEmpty)

  private def recordNotFound(kind: String, key: String, ttl: Duration): ZIO[MavenCache, Nothing, Unit] =
    val seconds = ttl.toSeconds
    withDb("write", ()):
      sql"""insert into not_found (kind, key, expires_at) values ($kind, $key, now() + make_interval(secs => $seconds))
            on conflict (kind, key) do update set expires_at = excluded.expires_at""".zUpdate.unit

  /** Deletes rows not read in [[unusedFor]] and expired "not found"s. */
  val prune: ZIO[MavenCache, Nothing, Unit] =
    val days = unusedFor.toDays.toInt
    for
      metadata <- withDb("prune", 0)(sql"delete from artifact_metadata where accessed_at < now() - make_interval(days => $days)".zUpdate)
      listings <- withDb("prune", 0)(sql"delete from group_listing where accessed_at < now() - make_interval(days => $days)".zUpdate)
      notFound <- withDb("prune", 0)(sql"delete from not_found where expires_at < now()".zUpdate)
      _        <- ZIO.logAnnotate(
                    LogAnnotation("metadata", metadata.toString), LogAnnotation("listings", listings.toString), LogAnnotation("notFound", notFound.toString),
                  )(ZIO.logInfo("Maven cache pruned"))
    yield ()
