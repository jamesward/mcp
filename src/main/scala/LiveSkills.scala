import com.jamesward.zio_git.{ObjectId, hex, given}
import com.jamesward.ziohttp.mcp.{LogLevel as _, *}
import zio.*

/**
 * The skills being served, kept at the tip of the source's main branch.
 *
 * Whatever goes wrong with a newer commit, the skills already served stay: a source that can't be
 * reached is tried again at the next poll, and a commit that can't be served is skipped until main moves.
 */
final class LiveSkills private (source: SkillsSource, ref: Ref[LiveSkills.State]):
  import LiveSkills.*

  val state: UIO[State] = ref.get

  /** Serves main's newest commit if that isn't already served or rejected. Only `poll` calls it, so there are no concurrent refreshes. */
  val refresh: IO[SkillsError, Unit] =
    for
      commit <- source.main
      state  <- ref.get
      _      <- update(commit).unless(commit == state.commit || state.rejected.contains(commit))
      // main moved back to what is served (a revert by force push)
      _      <- ref.update(_.copy(rejected = None)).when(commit == state.commit)
    yield ()

  private def update(commit: ObjectId): IO[SkillsError, Unit] =
    source.files(commit).flatMap(Skills.load).foldZIO(
      error =>
        ZIO.logLevel(error.logLevel)(ZIO.log(s"Can't serve jamesward/skills at ${commit.hex}, keeping the current skills: $error")) *>
          ref.update(_.copy(rejected = Some(commit)))
            .when(error.rejectsCommit).unit,
      skills => ref.set(State(commit, skills, rejected = None)) *> ZIO.logInfo(s"Serving jamesward/skills at ${commit.hex}"),
    )

  // Handles the whole cause, so that a defect is logged (ERROR) and the polling goes on.
  private val poll: UIO[Unit] =
    refresh.timeoutFail(SkillsError.TimedOut)(PollTimeout)
      .catchAllCause: cause =>
        val level = if cause.isDie then LogLevel.Error else cause.failureOption.fold(LogLevel.Warning)(_.logLevel)
        ZIO.logLevel(level)(ZIO.logCause("Checking jamesward/skills failed, keeping the current skills", cause))

  val resources: McpResourceSource[Any] = new McpResourceSource[Any]:
    def listResources(ctx: McpToolContext): UIO[Chunk[ResourceDefinition]] =
      state.flatMap(_.skills.resources.listResources(ctx))
    def listResourceTemplates(ctx: McpToolContext): UIO[Chunk[ResourceTemplateDefinition]] =
      state.flatMap(_.skills.resources.listResourceTemplates(ctx))
    def readResource(uri: String, ctx: McpToolContext): IO[ToolError, Chunk[ResourceContents]] =
      state.flatMap(_.skills.resources.readResource(uri, ctx))

  private val skillsSource: McpSkillsSource[Any] = new McpSkillsSource[Any]:
    def list(params: McpSkillsListParams, ctx: McpRequestContext): IO[McpSkillsSourceError, McpSkillsListResult] =
      state.flatMap(_.skills.source.list(params, ctx))
    def get(uri: McpSkillUri, ctx: McpRequestContext): IO[McpSkillsSourceError, McpSkillEntry] =
      state.flatMap(_.skills.source.get(uri, ctx))

  private val directory: McpSkillsDirectorySource[Any] = new McpSkillsDirectorySource[Any]:
    def read(params: ResourceDirectoryReadParams, ctx: McpRequestContext): IO[McpSkillsSourceError, ResourcesListResult] =
      state.flatMap(_.skills.directory.read(params, ctx))

  val extensions: McpExtensions[Any] = McpSkills.withDirectory(skillsSource, directory)

object LiveSkills:

  /** What is served, and main's newest commit if that one can't be. */
  final case class State(commit: ObjectId, skills: McpSkillsJars, rejected: Option[ObjectId])

  val PollInterval: Duration = 1.minute
  private val PollTimeout: Duration = 45.seconds

  // Heroku allows a dyno 60 seconds to start listening.
  private val startupRetries = Schedule.exponential(1.second) && Schedule.recurs(3)

  private def load(source: SkillsSource, commit: ObjectId): IO[SkillsError, McpSkillsJars] =
    source.files(commit).flatMap(Skills.load)

  /** Main's skills, or the latest release's when main's can't be served, so a broken skill on main doesn't stop a restart. */
  private def initial(source: SkillsSource): IO[SkillsError, State] =
    source.main.flatMap: main =>
      load(source, main).map(State(main, _, rejected = None)).catchSome:
        case error if error.rejectsCommit =>
          for
            _       <- ZIO.logError(s"Can't serve jamesward/skills at ${main.hex}, using the latest release: $error")
            release <- source.latestRelease
            skills  <- load(source, release)
          yield State(release, skills, rejected = Some(main))

  /** The skills as they are now; nothing refreshes them until `refresh`. */
  def make(source: SkillsSource): IO[SkillsError, LiveSkills] =
    for
      state <- initial(source).retry(startupRetries && Schedule.recurWhile[SkillsError](!_.rejectsCommit))
      ref   <- Ref.make(state)
      _     <- ZIO.logInfo(s"Serving jamesward/skills at ${state.commit.hex}")
    yield LiveSkills(source, ref)

  /** The skills, refreshed every `PollInterval` until the scope closes. */
  def polling(source: SkillsSource): ZIO[Scope, SkillsError, LiveSkills] =
    make(source).tap(_.poll.delay(PollInterval).forever.forkScoped)

  val layer: ZLayer[SkillsSource, SkillsError, LiveSkills] =
    ZLayer.scoped(ZIO.serviceWithZIO[SkillsSource](polling))
