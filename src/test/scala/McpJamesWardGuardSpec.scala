import com.jamesward.zio_http_guard.guard.Guard
import zio.*
import zio.http.*
import zio.test.*
import zio.test.TestAspect.*

object McpJamesWardGuardSpec extends ZIOSpecDefault:

  private def stub(guard: Guard): Routes[Any, Response] =
    Routes(
      Method.GET / "health" -> Handler.text("healthy"),
      Method.GET / "page"   -> Handler.text("page"),
    ).sandbox @@ guard.middleware

  // The guard identifies a client by X-Forwarded-For (Heroku's router appends it); a request without it isn't judged.
  private def from(ip: String, path: Path): Request =
    Request.get(URL(path)).addHeader("X-Forwarded-For", ip)

  private def text(routes: Routes[Any, Response], request: Request): URIO[Scope, String] =
    routes.runZIO(request).flatMap(_.body.asString).orDie

  // A Chrome User-Agent whose client hints name another version: `client-hints` confirms (and flags) it.
  private def contradictoryHints(request: Request): Request =
    request
      .addHeader(Header.UserAgent.name, "Mozilla/5.0 Chrome/140.0.0.0 Safari/537.36")
      .addHeader("Sec-CH-UA", "\"Google Chrome\";v=\"99\"")

  override def spec =
    suite("McpJamesWardGuard")(
      test("a probe path is a 404 and flags the client; other clients still pass"):
        for
          guard  <- McpJamesWardGuard.make
          routes  = stub(guard)
          probe  <- routes.runZIO(from("10.0.0.1", Path.root / ".env"))
          after  <- text(routes, from("10.0.0.1", Path.root / "page"))
          other  <- text(routes, from("10.0.0.2", Path.root / "page"))
        yield assertTrue(probe.status.code == 404, after != "page", other == "page")
      ,
      test("MCP's OAuth discovery under the endpoint doesn't flag the client"):
        for
          guard     <- McpJamesWardGuard.make
          routes     = stub(guard)
          discovery <- routes.runZIO(from("10.0.0.3", Path.root / "mcp" / ".well-known" / "oauth-protected-resource"))
          root      <- routes.runZIO(from("10.0.0.3", Path.root / ".well-known" / "oauth-authorization-server"))
          after     <- text(routes, from("10.0.0.3", Path.root / "page"))
        yield assertTrue(discovery.status.code == 404, root.status.code == 404, after == "page")
      ,
      test("/health passes for a flagged client and never flags one"):
        for
          guard   <- McpJamesWardGuard.make
          routes   = stub(guard)
          _       <- routes.runZIO(from("10.0.0.4", Path.root / ".env"))
          flagged <- text(routes, from("10.0.0.4", Path.root / "health"))
          hints   <- text(routes, contradictoryHints(from("10.0.0.5", Path.root / "health")))
          after   <- text(routes, from("10.0.0.5", Path.root / "page"))
          blocked <- text(routes, contradictoryHints(from("10.0.0.6", Path.root / "page")))
        yield assertTrue(flagged == "healthy", hints == "healthy", after == "page", blocked != "page")
      ,
      test("a request's defect is one ERROR with its cause, request_id and client_ip, answered 500 and in the request log"):
        val routes  = McpJamesWardGuard(Routes(Method.GET / "boom" -> handler(ZIO.dieMessage("boom").as(Response.ok))))
        val request = from("10.0.0.8", Path.root / "boom").addHeader("X-Request-ID", "boom-1")
        for
          guard    <- McpJamesWardGuard.make
          response <- routes.runZIO(request).provideSomeLayer[Scope](ZLayer.succeed(guard))
          output   <- ZTestLogger.logOutput
        yield
          // plain values only, as below
          val errors = output.filter(_.logLevel.label == "ERROR")
          val dies   = errors.map(_.cause.isDie)
          val logged = (errors ++ output.filter(_.message() == "Http request served")).map(_.annotations)
          assertTrue(
            response.status.code == 500,
            dies == Chunk(true),
            logged.map(_.get("request_id")) == Chunk(Some("boom-1"), Some("boom-1")),
            logged.map(_.get("client_ip")) == Chunk(Some("10.0.0.8"), Some("10.0.0.8")),
            logged.last.get("status_code").contains("500"),
          )
      ,
      test("the server guards every path and its log entries carry request_id and the guard's annotations"):
        def get(port: Int, path: String, id: String): ZIO[Client, Throwable, Int] =
          ZIO.fromEither(URL.decode(s"http://localhost:$port$path")).flatMap: url =>
            Client.batched(Request.get(url).addHeader("X-Forwarded-For", "10.0.0.7").addHeader("X-Request-ID", id)).map(_.status.code)
        for
          skills  <- FakeSkillsSource.make(FakeSkillsSource.good).flatMap(LiveSkills.make)
          port    <- Server.install(McpJamesWard.routes(skills))
          probe   <- get(port, "/.env", "probe-1")
          health  <- get(port, "/health", "health-1")
          flagged <- get(port, "/unrouted", "flagged-1")
          output  <- ZTestLogger.logOutput
        yield
          // plain values only: a failed assertion rendering a log entry's fiber refs overflows the stack
          val blocked = output.filter(_.message().startsWith("guard_blocked")).map(_.annotations)
          val served  = output.filter(_.message() == "Http request served").map(_.annotations)
          assertTrue(
            probe == 404,
            health == 200,
            blocked.map(_.get("request_id")) == Chunk(Some("probe-1"), Some("flagged-1")),
            blocked.map(_.get("guard_reason")) == Chunk(Some("probe"), Some("flagged")),
            served.map(_.get("request_id")) == Chunk(Some("health-1")),
            served.forall(_.get("client_ip").contains("10.0.0.7")),
            served.forall(_.get("guard_tier").contains("Confirmed")),
          )
      .provide(Server.defaultWith(_.onAnyOpenPort), Client.default, McpJamesWardGuard.layer),
    ) @@ withLiveClock @@ timeout(1.minute)
