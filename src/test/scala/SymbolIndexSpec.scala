import com.jamesward.zio_mavencentral.MavenCentral.{ArtifactId, GroupArtifact, GroupArtifactVersion, GroupId, Version}
import zio.*
import zio.test.*

/** The Postgres symbol index against a real (Testcontainers) database: lookups, re-indexing, and artifact-name search. */
object SymbolIndexSpec extends ZIOSpecDefault:

  private def gav(g: String, a: String, v: String) = GroupArtifactVersion(GroupId(g), ArtifactId(a), Version(v))
  private def ga(g: String, a: String) = GroupArtifact(GroupId(g), ArtifactId(a))

  private val judge = ga("com.example", "judge")
  private val other = ga("org.other", "lib")

  private val seedTwo =
    SymbolIndex.replace(gav("com.example", "judge", "1.0"), Set("com.example.JevJudge", "com.example.Outer.Builder")) *>
      SymbolIndex.replace(gav("org.other", "lib", "2.0"), Set("org.other.JudgeFactory"))

  private val none = Set.empty[GroupArtifact]

  /** Runs `lookup` for each query and checks what it finds, labelled with the query. */
  private def finds[R, E](lookup: String => ZIO[R, E, Set[GroupArtifact]])(cases: (String, Set[GroupArtifact])*): ZIO[R, E, TestResult] =
    ZIO.foreach(cases.toList)((query, expected) => lookup(query).map(found => assertTrue(found == expected) ?? query))
      .map(_.reduce(_ && _))

  private def replace(gav: GroupArtifactVersion, fqns: String*) = SymbolIndex.replace(gav, fqns.toSet)

  override def spec = suite("SymbolIndex")(

    test("exact lookups match a simple name, full name or package, in any case"):
      seedTwo *> finds(SymbolIndex.exact)(
        "jevjudge"             -> Set(judge),
        "JEVJUDGE"             -> Set(judge),
        "com.example.JevJudge" -> Set(judge),
        "com.example"          -> Set(judge),
        "Judge"                -> none,
      )
    ,
    test("containing lookups match any part of a full name; similar lookups match close spellings"):
      for
        _          <- seedTwo
        containing <- finds(SymbolIndex.containing)(
                        "udg"             -> Set(judge, other),
                        "Outer.Builder"   -> Set(judge),
                        "example builder" -> Set(judge),
                      )
        similar    <- finds(SymbolIndex.similar(_, 20))(
                        "JevJudg"      -> Set(judge),
                        "JudgeFactroy" -> Set(other),
                      )
      yield containing && similar
    ,
    test("LIKE wildcards in a query match literally"):
      for
        _          <- seedTwo
        containing <- finds(SymbolIndex.containing)("%" -> none, "_" -> none)
        exact      <- finds(SymbolIndex.exact)("%" -> none)
      yield containing && exact
    ,
    test("re-indexing replaces an artifact's symbols, and an older version doesn't overwrite a newer one"):
      for
        v2      <- replace(gav("com.example", "judge", "2.0"), "com.example.Kept", "com.example.Removed")
        v1      <- replace(gav("com.example", "judge", "1.0"), "com.example.Old")
        old     <- SymbolIndex.exact("old")
        v3      <- replace(gav("com.example", "judge", "3.0"), "com.example.Kept")
        lookups <- finds(SymbolIndex.exact)("kept" -> Set(judge), "removed" -> none)
        indexed <- SymbolIndex.indexedVersion(judge)
      yield assertTrue(v2, !v1, old.isEmpty, v3, indexed.contains(Version("3.0"))) && lookups
    ,
    test("doc pages that aren't symbols are not indexed"):
      for
        _          <- replace(gav("com.example", "judge", "1.0"), "index-all", "package-summary", ".zio-mavencentral", "com.example.Real")
        exact      <- finds(SymbolIndex.exact)("index-all" -> none, "real" -> Set(judge))
        containing <- finds(SymbolIndex.containing)("summary" -> none, "mavencentral" -> none)
      yield exact && containing
    ,
    test("artifact-name search: every part must match, and a trailing version is dropped only when the full query matches nothing"):
      val databind2 = ga("com.fasterxml.jackson.core", "jackson-databind")
      val databind3 = ga("tools.jackson.core", "jackson-databind")
      val nullable  = ga("org.openapitools", "jackson-databind-nullable")
      val springAi  = ga("org.springframework.ai", "spring-ai-openai")
      val all       = Set(databind2, databind3, nullable, springAi)
      for
        _         <- ZIO.foreachDiscard(all.toList)(a => replace(GroupArtifactVersion(a.groupId, a.artifactId, Version("1.0")), "com.example.Placeholder"))
        byName    <- finds(SymbolSearch.searchGroupArtifacts)(
                       "jackson-databind 3.0.0" -> Set(databind2, databind3, nullable),
                       "tools.jackson"          -> Set(databind3),
                       "JACKSON Nullable"       -> Set(nullable),
                       "3.0.0"                  -> none,
                       "("                      -> none,
                       "rubric("                -> none,
                     )
        artifacts <- SymbolIndex.allGroupArtifacts
        groupIds  <- SymbolIndex.allGroupIds
        inGroup   <- SymbolIndex.groupArtifactsIn(databind2.groupId)
        noGroup   <- SymbolIndex.groupArtifactsIn(GroupId("no.such.group"))
      yield byName && assertTrue(
        artifacts == all,
        groupIds == all.map(_.groupId),
        inGroup == all.filter(_.groupId == databind2.groupId),
        noGroup.isEmpty,
      )
    ,
    test("symbol search matches containing names, then similar spellings, and short queries only match exactly"):
      seedTwo *> finds(SymbolSearch.symbolArtifacts)(
        "JevJudge"      -> Set(judge),
        "udg"           -> Set(judge, other),
        "JevJuge"       -> Set(judge),
        "ud"            -> none,
        "Outer.Builder" -> Set(judge),
        "com.example"   -> Set(judge),
      )
    ,
    test("a query that is one artifact's exact simple name still finds every artifact containing it"):
      // Production regression: "jev" is the simple name of `EvidenceFilterMode.Jev`, so an
      // exact-first search returned that artifact alone instead of all 9 containing "jev".
      replace(gav("com.example", "judge", "1.0"), "com.example.Mode.Jev") *>
        replace(gav("org.other", "lib", "1.0"), "org.other.JevJudge") *>
        finds(SymbolSearch.symbolArtifacts)("jev" -> Set(judge, other))
    ,
    test("similar spellings keep only the artifacts nearly as close as the best match"):
      // Production: "ObjectMaper" returned 20 artifacts, most with loosely similar names.
      replace(gav("com.example", "judge", "1.0"), "com.example.ObjectMapper") *>
        replace(gav("org.other", "lib", "1.0"), "org.other.ObjectMapperFactoryBean") *>
        finds(SymbolSearch.symbolArtifacts)("ObjectMaper" -> Set(judge))
    ,
    test("dotted queries aren't matched by spelling, and an undotted short query isn't a package"):
      // Production: "zio.cache.Cache" (zio-cache_3 not indexed yet) returned 20 artifacts with a
      // `Cache`, and "IO" returned 350 artifacts with any class under `io.`.
      replace(gav("com.example", "judge", "1.0"), "com.example.cache.Cache", "io.example.Thing") *>
        finds(SymbolSearch.symbolArtifacts)(
          "zio.cache.Cache" -> none,
          "IO"              -> none,
          "io.example"      -> Set(judge),
        )

  ).provide(PostgresContainer.freshDatabase, SymbolIndex.layer)
