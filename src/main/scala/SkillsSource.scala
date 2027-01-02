import com.jamesward.zio_git.*
import zio.*

import java.io.IOException
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

enum SkillsError:
  case Fetch(cause: GitError)
  case TimedOut
  case Io(cause: IOException)
  case NotServable(skipped: Chunk[com.jamesward.ziohttp.mcp.McpSkillsJarsSkipped])
  case NoSkills

  /** Whether the commit itself is bad, so that reading it again can't help. */
  def rejectsCommit: Boolean = this match
    case NotServable(_) | NoSkills      => true
    case Fetch(_) | TimedOut | Io(_)    => false

  /** WARN for trouble that passes by itself (GitHub or the network), ERROR for what stays until someone fixes it. */
  def logLevel: LogLevel = this match
    case TimedOut | Fetch(GitError.Transport(_)) => LogLevel.Warning
    case Fetch(GitError.HttpError(status, _)) if status >= 500 || status == 429 || status == 408 => LogLevel.Warning
    case _ => LogLevel.Error

/** Where the skills come from: every file under a commit's `skills/` directory, keyed by its path in it (`<name>/SKILL.md`). */
trait SkillsSource:
  /** The newest commit on the main branch. Cheap enough to poll. */
  def main: IO[SkillsError, ObjectId]
  /** The newest release's commit. */
  def latestRelease: IO[SkillsError, ObjectId]
  def files(commit: ObjectId): IO[SkillsError, Map[String, Chunk[Byte]]]

object SkillsSource:

  // github.com/jamesward/skills
  val github: ZLayer[GitHttp, SkillsError, SkillsSource] =
    ZLayer.fromZIO:
      for
        git  <- ZIO.service[GitHttp]
        repo <- ZIO.fromEither(RepoUrl.parse("https://github.com/jamesward/skills.git")).mapError(SkillsError.Fetch(_))
      yield GitHub(git, repo)

  final case class GitHub(git: GitHttp, repo: RepoUrl) extends SkillsSource:
    // One request that lists the repository's refs (about 8 KB), without any objects.
    def main: IO[SkillsError, ObjectId] =
      git.resolveCommit(repo, Some("main")).mapError(SkillsError.Fetch(_))

    def latestRelease: IO[SkillsError, ObjectId] =
      git.refs(repo).flatMap: refs =>
        val newest = newestRelease(refs.tags.map(_.name))
        ZIO.fromOption(newest.flatMap(tag => refs.resolveToCommit(RefName(s"refs/tags/$tag"))))
          .orElseFail(GitError.RefNotFound("skills-X.Y.Z"))
      .mapError(SkillsError.Fetch(_))

    def files(commit: ObjectId): IO[SkillsError, Map[String, Chunk[Byte]]] =
      for
        path  <- ZIO.fromEither(RepoPath.parse("skills")).orDieWith(IllegalArgumentException(_))
        _     <- ZIO.logInfo(s"Reading skills from ${repo.base} at ${commit.hex}")
        files <- git.readFilesUnder(repo, commit, path).mapError(SkillsError.Fetch(_))
      yield files

  private val ReleaseTag = """skills-(\d{1,9})\.(\d{1,9})\.(\d{1,9})""".r

  /** The newest `skills-X.Y.Z` tag, by version. */
  def newestRelease(tags: List[String]): Option[String] =
    tags.collect { case tag @ ReleaseTag(major, minor, patch) => (major.toInt, minor.toInt, patch.toInt) -> tag }
      .maxByOption(_._1)
      .map(_._2)

  /** The files under a local directory. */
  def directory(dir: Path): IO[SkillsError, Map[String, Chunk[Byte]]] =
    ZIO.attemptBlockingIO:
      val stream = Files.walk(dir)
      try
        stream.iterator().asScala.filter(Files.isRegularFile(_)).map: file =>
          dir.relativize(file).iterator().asScala.mkString("/") -> Chunk.fromArray(Files.readAllBytes(file))
        .toMap
      finally stream.close()
    .mapError(SkillsError.Io(_))
