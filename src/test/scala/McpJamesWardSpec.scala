import com.jamesward.zio_git.hex
import com.jamesward.ziohttp.mcp.*
import com.jamesward.ziohttp.mcp.client.*
import zio.*
import zio.http.*
import zio.test.*
import zio.test.TestAspect.*

import java.nio.file.{Files, Path, Paths}
import zio.schema.codec.JsonCodec.schemaBasedBinaryCodec
import scala.jdk.CollectionConverters.*

object McpJamesWardSpec extends ZIOSpecDefault:

  // Tests fork with the project root as the working directory.
  private val skillsDir: Path = Paths.get("src/test/resources/skills")

  private val liveSkills: IO[SkillsError, LiveSkills] = FakeSkillsSource.make(FakeSkillsSource.good).flatMap(LiveSkills.make)

  private val skillNames: Task[Set[String]] =
    ZIO.attemptBlocking:
      Files.list(skillsDir).iterator().asScala
        .filter(dir => Files.isRegularFile(dir.resolve("SKILL.md")))
        .map(_.getFileName.toString)
        .toSet

  private def skillUri(name: String): String = s"skill://jamesward/skills/$name/SKILL.md"

  private def connect(port: Int): ZIO[Client & Scope, McpClientError, McpSkillsClient] =
    McpSkillsClient.connect(McpClientConfig(s"http://localhost:$port/"))

  override def spec =
    suite("McpJamesWard")(
      test("serves every skill from the source"):
        for
          names  <- skillNames
          skills <- liveSkills
          port   <- Server.install(McpJamesWard.routes(skills))
          client <- connect(port)
          page   <- client.list()
        yield assertTrue(
          names.nonEmpty,
          page.skills.map(_.uri.value).toSet == names.map(skillUri),
          page.nextCursor.isEmpty,
        )
      ,
      test("a skill's files read back with their content"):
        for
          expected <- ZIO.attemptBlocking(Files.readString(skillsDir.resolve("hello/references/greetings.md")))
          skills   <- liveSkills
          port     <- Server.install(McpJamesWard.routes(skills))
          client   <- connect(port)
          uri      <- ZIO.fromEither(McpSkillUri.parse(skillUri("hello")))
          entry    <- client.get(uri)
          body     <- client.readSkill(uri)
          refUri   <- ZIO.fromEither(McpSkillResourceUri.parse("skill://jamesward/skills/hello/references/greetings.md"))
          refs     <- client.readResource(refUri)
        yield assertTrue(
          entry.uri == uri,
          body.flatMap(_.mimeType) == Chunk("text/markdown"),
          refs.flatMap(_.text) == Chunk(expected),
        )
      ,
      test("GET /health answers 200 with the number of skills and their commit"):
        for
          skills   <- liveSkills
          response <- McpJamesWard.routes(skills).runZIO(Request.get(URL.root / "health"))
          health   <- response.body.to[McpJamesWard.Health]
        yield assertTrue(
          response.status.code == 200,
          health == McpJamesWard.Health("ok", 2, FakeSkillsSource.good.hex, None),
        )
      ,
      test("a connected client sees the skills change when main moves"):
        for
          source <- FakeSkillsSource.make(FakeSkillsSource.good)
          skills <- LiveSkills.make(source)
          port   <- Server.install(McpJamesWard.routes(skills))
          client <- connect(port)
          before <- client.list()
          _      <- source.moveMain(FakeSkillsSource.fewer) *> skills.refresh
          after  <- client.list()
        yield assertTrue(before.skills.size == 2, after.skills.map(_.uri.value) == Chunk(skillUri("hello")))
      ,
      test("a plain request reads a skill without a session"):
        val read = """{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"skill://jamesward/skills/hello/SKILL.md"}}"""
        for
          skills   <- liveSkills
          response <- McpJamesWard.routes(skills).runZIO(
                        Request.post(URL.root, Body.fromString(read))
                          .addHeader("Content-Type", "application/json")
                          .addHeader("Accept", "application/json, text/event-stream")
                      )
          body     <- response.body.asString
        yield assertTrue(response.status.code == 200, body.contains("name: hello"))
      ,
      test("log entries made while handling a request carry its X-Request-ID"):
        for
          skills <- liveSkills
          routes  = McpJamesWard.routes(skills)
          _      <- routes.runZIO(Request.post(URL.root, Body.empty).addHeader("X-Request-ID", "abc-123"))
          _      <- routes.runZIO(Request.post(URL.root, Body.empty))
          output <- ZTestLogger.logOutput
        yield
          val ids = output.map(_.annotations.get("request_id"))
          assertTrue(
            ids.contains(Some("abc-123")),
            ids.contains(None),
            ids.flatten.forall(_ == "abc-123"),
          )
      ,
    ).provideSome[Scope](
      Server.defaultWith(_.onAnyOpenPort),
      Client.default,
      McpJamesWardGuard.layer,
    ) @@ withLiveClock @@ timeout(2.minutes) @@ sequential
