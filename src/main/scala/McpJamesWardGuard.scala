import com.jamesward.zio_http_guard.guard.*
import zio.*
import zio.http.*

/**
 * mcp.jamesward.com's configuration of zio-http-guard, applied outermost to every route, MCP included.
 *
 * - `probe-shape` answers scanner paths (`.env`, `.php`, `wp-admin`, …; `Probe.suspectPath`) with a
 *   `404` and flags the client for `GUARD_FLAG_FOR`.
 * - `client-hints` blocks requests whose Chrome client hints contradict their User-Agent.
 *
 * No route budgets new keys (`NewKeyPerClient`): the skills are read once at startup and every request
 * is answered from memory, with no outbound fetch, third-party parsing, model call or storage.
 *
 * `GET /health` is heroku-ops' probe: no detector judges it and it passes even for a flagged client.
 *
 * Thresholds, actions and the mode are `GUARD_*` config vars (zio-http-guard's README).
 */
object McpJamesWardGuard:

  private given CanEqual[Method, Method] = CanEqual.derived

  def isHealth(request: Request): Boolean =
    request.method == Method.GET && request.path.segments.toList == List("health")

  // MCP clients' OAuth discovery tries `.well-known` under the endpoint too
  // (`/mcp/.well-known/oauth-protected-resource`), which `Probe.suspectPath` allows only as the first
  // segment: judge the path without its `.well-known` segments, so an MCP client isn't flagged.
  private def isProbe(path: Path): Boolean =
    Probe.suspectPath(path.segments.filterNot(_ == ".well-known").foldLeft(Path.root)(_ / _))

  // A detector that never judges the health check, so it can't flag heroku-ops' probe.
  private def exceptHealth(detector: Detector): Detector =
    Detector(detector.name, (request, client) => if isHealth(request) then ZIO.none else detector.check(request, client))

  val make: ZIO[Scope, Config.Error, Guard] =
    for
      config <- ZIO.config(GuardConfig.config())
      guard  <- Guard.make(
                  config,
                  Chunk(Probe.path(isProbe), ClientHints.detector).map(exceptHealth),
                  // a client flagged by its other requests still gets the health check
                  actionFor = (_, request) => Option.when(isHealth(request))(Action.Pass),
                )
    yield guard

  val layer: ZLayer[Any, Config.Error, Guard] = ZLayer.scoped(make)

  // A request no route matches gets the 404 of a route of its own, so the guard judges it too. The
  // server joins the routes it serves to its own empty `Routes` (zio-http 3.12.0's
  // `NettyDriver.addApp`, `oldApp ++ newApp`), which keeps that one's unmatched-path handler and drops
  // the middleware's: without this route a probe of a path no route serves was never judged or flagged.
  private val unmatched: Routes[Any, Nothing] =
    Routes(RoutePattern.any -> Handler.notFound)

  /**
   * `routes` (and every unmatched path) behind the guard, with the request logger (and what identifies
   * a client) inside it, so the request-served line carries the guard's annotations, and the request id
   * outermost, so that line and the guard's `guard_blocked` lines carry `request_id`.
   */
  def apply[Env, Err](routes: Routes[Env, Err]): Routes[Env & Guard, Err] =
    (routes ++ unmatched) @@ Middleware.requestLogging(loggedRequestHeaders = ClientId.identifyingHeaders) @@ Guard.fromEnvironment @@ AppLogging.requestId
