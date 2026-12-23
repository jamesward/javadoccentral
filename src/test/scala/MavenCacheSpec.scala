import Db.given
import com.augustnagro.magnum.*
import com.augustnagro.magnum.ziomagnum.*
import com.jamesward.zio_mavencentral.{JarCache, MavenCentral}
import com.jamesward.zio_mavencentral.MavenCentral.{ArtifactId, GroupArtifact, GroupArtifactVersion, GroupId, JarMeta, Listings, MavenCentralRepo, Mirror, NotFoundError}
import nl.vroste.rezilience.Bulkhead
import zio.*
import zio.http.{Client, Handler, MediaType, Method, Request, Response, Routes, Server, Status, URL, trailing}
import zio.test.*

import java.io.File
import java.nio.file.Files
import javax.sql.DataSource

/**
 * The Postgres cache in front of Maven Central, against a fake repo1 and GCS
 * mirror on a local server: what is served from Postgres, what reaches
 * upstream (and when), and that only repo1's "not found" is remembered.
 */
object MavenCacheSpec extends ZIOSpecDefault:

  given CanEqual[String, String] = CanEqual.derived

  type Answer = (String, Request) => Response

  /** The fake mirrors: answers per mirror, and every request they got (mirror, path). */
  final case class Fakes(answers: Ref[Map[String, Answer]], seen: Ref[Chunk[(String, String)]], port: Int):
    def set(mirror: String)(answer: Answer): UIO[Unit] = answers.update(_ + (mirror -> answer))
    def asked(mirror: String): UIO[Chunk[String]] = seen.get.map(_.collect { case (m, p) if m == mirror => p })
    def clearSeen: UIO[Unit] = seen.set(Chunk.empty)
    def url(mirror: String): URL = URL.decode(s"http://localhost:$port/$mirror/maven2/").toOption.get

  private val fakesLayer: ZLayer[Server, Nothing, Fakes] =
    ZLayer.fromZIO:
      for
        answers <- Ref.make(Map.empty[String, Answer])
        seen    <- Ref.make(Chunk.empty[(String, String)])
        handler = Handler.fromFunctionZIO[Request]: request =>
          val segments = request.path.segments
          val mirror   = segments.headOption.getOrElse("")
          val path     = segments.drop(2).mkString("/") + (if request.path.hasTrailingSlash then "/" else "")
          seen.update(_ :+ (mirror -> path)) *> answers.get.map(_.get(mirror).fold(Response.status(Status.NotFound))(_(path, request)))
        port    <- Server.install(Routes(Method.ANY / trailing -> handler))
      yield
        Fakes(answers, seen, port)

  private val repoLayer: ZLayer[Client & Fakes, Nothing, MavenCentralRepo] =
    ZLayer.service[Fakes].flatMap: env =>
      val fakes = env.get
      MavenCentralRepo.custom(
        mirrors = List(
          // Rows from this fake repo1 are marked `from_fallback` (only the real repo1's URL counts),
          // which only shortens their TTL; the tests age rows explicitly.
          Mirror(fakes.url("repo1"), authoritative = true, Listings.Html),
          Mirror(fakes.url("gcs"), authoritative = false, Listings.Unsupported),
        ),
        requestTimeout = 2.seconds,
      )

  private def metadata(versions: String*): String =
    s"<metadata><versioning><versions>${versions.map(v => s"<version>$v</version>").mkString}</versions></versioning></metadata>"

  private val ga = GroupArtifact(GroupId("com.foo"), ArtifactId("bar"))
  private val metadataPath = "com/foo/bar/maven-metadata.xml"

  /** repo1's HTML listing of `com/foo/` with these artifactIds. */
  private def listing(names: String*): Answer = (p, _) =>
    if p == "com/foo/" then Response.text(names.map(n => s"<a href=\"$n/\">$n/</a>").mkString("\n")).contentType(MediaType.text.html)
    else Response.status(Status.NotFound)

  private def failure[E](exit: Exit[E, ?]): Option[E] = exit.causeOption.flatMap(_.failureOption)

  /** Ages the cached rows, as if fetched `ago` ago. */
  private def age(ago: Duration): ZIO[DataSource, Throwable, Unit] =
    ZIO.serviceWithZIO[DataSource]: ds =>
      given DataSource = ds
      val secs = ago.toSeconds
      sql"update artifact_metadata set fetched_at = now() - make_interval(secs => $secs)".zUpdate *>
        sql"update group_listing set fetched_at = now() - make_interval(secs => $secs)".zUpdate.unit

  private def clearDb: ZIO[DataSource, Throwable, Unit] =
    ZIO.serviceWithZIO[DataSource]: ds =>
      given DataSource = ds
      sql"truncate artifact_metadata, group_listing, not_found".zUpdate.unit

  /** Waits until upstream has had `n` requests for `path` (a background refresh). */
  private def awaitAsked(fakes: Fakes, mirror: String, path: String, n: Int): UIO[Unit] =
    fakes.asked(mirror).repeatUntil(_.count(_ == path) >= n).unit.timeout(5.seconds).unit

  def spec = suite("MavenCache")(
    test("versions: the second read comes from Postgres, not upstream") {
      for
        fakes  <- ZIO.service[Fakes]
        _      <- clearDb
        _      <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0", "1.1"))))
        first  <- MavenCache.versions(ga)
        _      <- fakes.clearSeen
        second <- MavenCache.versions(ga)
        asked  <- fakes.asked("repo1")
      yield
        assertTrue(first.map(_.toString) == Seq("1.1", "1.0"), second == first, asked.isEmpty)
    },
    test("a stale row is served at once and revalidated in the background with a 304") {
      val answer: Answer = (_, request) =>
        if request.headers.get("If-None-Match").contains("\"v1\"") then Response.status(Status.NotModified)
        else Response.text(metadata("1.0")).addHeader("ETag", "\"v1\"")
      for
        fakes         <- ZIO.service[Fakes]
        _             <- clearDb
        _             <- fakes.set("repo1")(answer)
        _             <- MavenCache.versions(ga)
        _             <- age(2.hours)
        _             <- fakes.clearSeen
        (took, stale) <- MavenCache.versions(ga).timed
        _             <- awaitAsked(fakes, "repo1", metadataPath, 1)
        // Give the refresh a moment to store its result.
        refreshed     <- ZIO.serviceWithZIO[DataSource] { ds =>
                           given DataSource = ds
                           sql"select count(*) from artifact_metadata where fetched_at > now() - interval '1 minute'".zQuery[Long].map(_.head)
                         }.repeatUntil(_ == 1L).timeout(5.seconds)
      yield assertTrue(stale.map(_.toString) == Seq("1.0"), took < 1.second, refreshed.contains(1L))
    },
    test("a row older than metadataMaxStale is refreshed before answering (#277)") {
      for
        fakes  <- ZIO.service[Fakes]
        _      <- clearDb
        _      <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0"))))
        _      <- MavenCache.versions(ga)
        _      <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0", "2.0"))))
        _      <- age(MavenCache.metadataMaxStale + 1.minute)
        latest <- MavenCache.latest(ga, includePreReleases = true)
        stable <- MavenCache.latest(ga)
      yield
        assertTrue(latest == MavenCentral.Version("2.0"), stable == MavenCentral.Version("2.0"))
    },
    test("versionPrefix picks the newest version in a line (#287)") {
      def latestIn(prefix: String, includePreReleases: Boolean = false) =
        MavenCache.latestInLine(ga, includePreReleases, prefix).mapBoth(_.toString, _.toString).either
      for
        fakes   <- ZIO.service[Fakes]
        _       <- clearDb
        _       <- fakes.set("repo1")(((_, _) => Response.text(metadata("3.8.0", "3.9.0", "3.9.1", "3.9.2-RC1", "3.10.0", "3.90.0", "4.0.0-RC1"))))
        dotted  <- latestIn("3.9.")
        number  <- latestIn("3.9")
        blank   <- latestIn(" ")
        onlyPre <- latestIn("4.")
        none    <- latestIn("5.")
        withPre <- latestIn("3.9", includePreReleases = true)
      yield assertTrue(
        dotted == Right("3.9.1"),
        number == Right("3.9.1"),
        blank == Right("3.90.0"),
        onlyPre == Right("4.0.0-RC1"),
        none == Left(MavenCache.NoVersionWithPrefix(ga, "5.", Some(MavenCentral.Version("3.90.0"))).toString),
        withPre == Right("3.9.2-RC1"),
      )
    },
    test("inLine: a prefix ending in a digit ends a number") {
      val v = MavenCentral.Version.apply
      assertTrue(
        MavenCache.inLine("3.9")(v("3.9")),
        MavenCache.inLine("3.9")(v("3.9.0")),
        MavenCache.inLine("3.9")(v("3.9-RC1")),
        !MavenCache.inLine("3.9")(v("3.90.0")),
        MavenCache.inLine("3.9.")(v("3.9.0")),
        !MavenCache.inLine("3.9.")(v("3.9")),
        MavenCache.inLine("2.")(v("2.13.0")),
      )
    },
    test("a version the cached row doesn't list refreshes it at once, but not more than every 5 minutes") {
      for
        fakes     <- ZIO.service[Fakes]
        _         <- clearDb
        _         <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0"))))
        _         <- MavenCache.versions(ga)
        _         <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0", "2.0"))))
        // Fresh row: no refresh yet.
        tooSoon   <- MavenCache.versionsIncluding(ga, MavenCentral.Version("2.0"))
        _         <- age(6.minutes)
        refreshed <- MavenCache.versionsIncluding(ga, MavenCentral.Version("2.0"))
      yield
        assertTrue(!tooSoon.contains(MavenCentral.Version("2.0")), refreshed.contains(MavenCentral.Version("2.0")))
    },
    test("repo1's 'not found' is remembered; GCS's isn't") {
      for
        fakes         <- ZIO.service[Fakes]
        _             <- clearDb
        _             <- fakes.set("repo1")(((_, _) => Response.status(Status.NotFound)))
        first         <- MavenCache.versions(ga).exit
        _             <- fakes.clearSeen
        second        <- MavenCache.versions(ga).exit
        askedAgain    <- fakes.asked("repo1")
        // repo1 down, GCS doesn't have it: unavailable, and nothing remembered.
        other         = GroupArtifact(GroupId("com.foo"), ArtifactId("new"))
        _             <- fakes.set("repo1")(((_, _) => Response.status(Status.ServiceUnavailable)))
        onFallback    <- MavenCache.versions(other).exit
        _             <- fakes.set("repo1")(((_, _) => Response.text(metadata("0.1"))))
        afterRecovery <- MavenCache.versions(other)
      yield
        assertTrue(
          failure(first).exists(_.isInstanceOf[MavenCentral.GroupIdOrArtifactIdNotFoundError]),
          failure(second).exists(_.isInstanceOf[MavenCentral.GroupIdOrArtifactIdNotFoundError]),
          askedAgain.isEmpty,
          failure(onFallback).exists(_.isInstanceOf[MavenCache.Unavailable]),
          afterRecovery.map(_.toString) == Seq("0.1"),
        )
    },
    test("Maven Central down: a stale row is still served") {
      for
        fakes  <- ZIO.service[Fakes]
        _      <- clearDb
        _      <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0"))))
        _      <- MavenCache.versions(ga)
        _      <- age(6.minutes)
        _      <- fakes.set("repo1")(((_, _) => Response.status(Status.ServiceUnavailable)))
        _      <- fakes.set("gcs")(((_, _) => Response.status(Status.ServiceUnavailable)))
        served <- MavenCache.versionsIncluding(ga, MavenCentral.Version("9.9"))
      yield
        assertTrue(served.map(_.toString) == Seq("1.0"))
    },
    test("listings: cached, and refreshed for an artifact the cached listing doesn't have") {
      for
        fakes     <- ZIO.service[Fakes]
        _         <- clearDb
        _         <- fakes.set("repo1")(listing("bar"))
        first     <- MavenCache.artifacts(GroupId("com.foo"))
        _         <- fakes.set("repo1")(listing("bar", "baz"))
        cached    <- MavenCache.artifacts(GroupId("com.foo"))
        _         <- age(11.minutes)
        refreshed <- MavenCache.artifactsIncluding(GroupId("com.foo"), ArtifactId("baz"))
      yield
        assertTrue(first.map(_.toString) == Seq("bar"), cached == first, refreshed.map(_.toString) == Seq("bar", "baz"))
    },
    test("a missing jar is remembered, so the next request doesn't download") {
      val gav = GroupArtifactVersion(ga.groupId, ga.artifactId, MavenCentral.Version("1.0"))
      def download(downloads: Ref[Int]): (GroupArtifactVersion, File) => ZIO[Client & MavenCentralRepo, JarCache.DownloadError, JarMeta] =
        (gav, _) => downloads.update(_ + 1) *> ZIO.fail(NotFoundError(gav.groupId, gav.artifactId, gav.version))
      for
        _          <- clearDb
        downloads  <- Ref.make(0)
        dir        <- ZIO.attemptBlockingIO(Files.createTempDirectory("maven-cache-spec").nn.toFile).orDie
        jarCache   <- JarCache.make(dir, download(downloads))
        misses     <- Bulkhead.make(4, 4)
        mavenCache <- ZIO.service[MavenCache]
        cache      = Extractor.JavadocCache(jarCache, misses, missing = Some(Extractor.MissingJars(mavenCache, "javadoc")))
        first      <- cache.get(gav).exit
        second     <- cache.get(gav).exit
        count      <- downloads.get
      yield assertTrue(
          failure(first).exists(_.isInstanceOf[NotFoundError]),
          failure(second).exists(_.isInstanceOf[NotFoundError]),
          count == 1,
        )
    },
    test("lookups say, without asking upstream, which reads would wait on Maven Central (the guard's metadata-miss)") {
      import MavenCache.Lookup
      val group   = GroupId("com.foo")
      val missing = GroupArtifact(GroupId("com.foo"), ArtifactId("missing"))
      for
        fakes        <- ZIO.service[Fakes]
        _            <- clearDb
        uncached     <- MavenCache.versionsLookup(ga) <*> MavenCache.listingLookup(group, None)
        _            <- fakes.set("repo1")((p, r) => if p == metadataPath then Response.text(metadata("1.0")) else listing("bar")(p, r))
        _            <- MavenCache.versions(ga) *> MavenCache.versions(missing).exit *> MavenCache.artifacts(group)
        _            <- fakes.clearSeen
        cached       <- MavenCache.versionsLookup(ga) <*> MavenCache.versionsLookup(missing) <*> MavenCache.listingLookup(group, None)
        listed       <- MavenCache.listingLookup(group, Some(ArtifactId("bar")))
        // A listing a minute old that lacks `baz` isn't refreshed for it yet.
        unlistedNew  <- MavenCache.listingLookup(group, Some(ArtifactId("baz")))
        _            <- age(MavenCache.metadataMaxStale + 1.minute)
        aged         <- MavenCache.versionsLookup(ga) <*> MavenCache.listingLookup(group, None) <*> MavenCache.listingLookup(group, Some(ArtifactId("baz")))
        asked        <- fakes.asked("repo1") <*> fakes.asked("gcs")
      yield assertTrue(
        uncached == (Lookup.Upstream, Lookup.Upstream),
        cached == (Lookup.Found, Lookup.NotFound, Lookup.Found),
        listed == Lookup.Found,
        unlistedNew == Lookup.Found,
        // Versions this old are refreshed before answering; the listing is served, but not for `baz`.
        aged == (Lookup.Upstream, Lookup.Found, Lookup.Upstream),
        asked == (Chunk.empty, Chunk.empty),
      )
    },
    test("prune drops rows not read in 30 days and expired 'not found's") {
      for
        fakes  <- ZIO.service[Fakes]
        _      <- clearDb
        _      <- fakes.set("repo1")(((_, _) => Response.text(metadata("1.0"))))
        _      <- MavenCache.versions(ga)
        _      <- ZIO.serviceWithZIO[DataSource] { ds =>
          given DataSource = ds
          sql"update artifact_metadata set accessed_at = now() - interval '31 days'".zUpdate *>
            sql"insert into not_found (kind, key, expires_at) values ('artifact', 'x:y', now() - interval '1 second')".zUpdate
        }
        _      <- MavenCache.prune
        counts <- ZIO.serviceWithZIO[DataSource] { ds =>
          given DataSource = ds
          sql"select count(*) from artifact_metadata".zQuery[Long] <*> sql"select count(*) from not_found".zQuery[Long]
        }
      yield
        assertTrue(counts._1.head == 0L, counts._2.head == 0L)
    },
  ).provide(
    Server.defaultWith(_.onAnyOpenPort),
    Client.default,
    fakesLayer,
    repoLayer,
    PostgresContainer.freshDatabase,
    MavenCache.layer,
    Scope.default,
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(3.minutes)
