import com.jamesward.zio_git.hex
import com.jamesward.zio_http_guard.guard.Guard
import com.jamesward.ziohttp.mcp.*
import zio.http.*
import zio.schema.{Schema, derived}
import zio.schema.codec.JsonCodec.schemaBasedBinaryCodec

object McpJamesWard:

  val name = "mcp.jamesward.com"
  val version = "1.0.0"

  // `GET /health`: heroku-ops' probe, and how the factory learns which commit of jamesward/skills is served.
  // `rejected` is a newer commit on main that can't be served.
  final case class Health(status: String, skills: Int, commit: String, rejected: Option[String]) derives Schema, CanEqual

  // Stateless: a request needs no `initialize` first, and a restart loses no sessions.
  def mcpServer(skills: LiveSkills): McpServer[Any] =
    McpServer(name, version)
      .mountedAt("/")
      .withExtensions(skills.extensions)
      .resourceSource(skills.resources)

  def health(skills: LiveSkills): Routes[Any, Response] =
    Routes(Method.GET / "health" -> handler(skills.state.map: state =>
      Response(body = Body.from(Health("ok", state.skills.entries.size, state.commit.hex, state.rejected.map(_.hex))))
    ))

  // Every route, MCP included, behind the guard (which also logs each request).
  def routes(skills: LiveSkills): Routes[Guard, Response] =
    McpJamesWardGuard(health(skills) ++ mcpServer(skills).statelessRoutes)
