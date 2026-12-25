import com.jamesward.zio_git.{GitError, ObjectId}
import zio.*

import java.nio.file.Paths

/** An in-memory jamesward/skills: what main and the latest release point at, and each commit's files. */
final case class FakeSkillsSource(mainRef: Ref[Option[ObjectId]], release: ObjectId, commits: Map[ObjectId, Map[String, Chunk[Byte]]], reads: Ref[Chunk[ObjectId]])
    extends SkillsSource:
  private val unreachable = SkillsError.Fetch(GitError.HttpError(503, "fake"))

  def main: IO[SkillsError, ObjectId] = mainRef.get.someOrFail(unreachable)
  def latestRelease: IO[SkillsError, ObjectId] = ZIO.succeed(release)
  def files(commit: ObjectId): IO[SkillsError, Map[String, Chunk[Byte]]] =
    reads.update(_ :+ commit) *> ZIO.fromOption(commits.get(commit)).orElseFail(SkillsError.Fetch(GitError.ObjectNotFound(commit)))

  def moveMain(commit: ObjectId): UIO[Unit] = mainRef.set(Some(commit))
  val goDown: UIO[Unit] = mainRef.set(None)

object FakeSkillsSource:

  private def commit(digit: Char): ObjectId = ObjectId.parse(digit.toString * 40).get

  /** The skills in src/test/resources/skills. */
  val good: ObjectId = commit('a')
  /** `good` without its `goodbye` skill. */
  val fewer: ObjectId = commit('b')
  /** A skill that can't be served. */
  val broken: ObjectId = commit('c')
  /** No skills at all. */
  val empty: ObjectId = commit('d')
  /** A commit whose files can't be fetched. */
  val missing: ObjectId = commit('e')

  def make(main: ObjectId, release: ObjectId = good): IO[SkillsError, FakeSkillsSource] =
    for
      skills       <- SkillsSource.directory(Paths.get("src/test/resources/skills"))
      brokenSkills <- SkillsSource.directory(Paths.get("src/test/resources/broken-skills"))
      mainRef      <- Ref.make(Option(main))
      reads        <- Ref.make(Chunk.empty[ObjectId])
    yield FakeSkillsSource(
      mainRef,
      release,
      Map(good -> skills, fewer -> skills.filterNot(_._1.startsWith("goodbye/")), broken -> (skills ++ brokenSkills), empty -> Map.empty),
      reads,
    )
