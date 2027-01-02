import FakeSkillsSource.*
import com.jamesward.zio_git.{GitError, ObjectId, given}
import zio.*
import zio.test.*
import zio.test.TestAspect.*

object LiveSkillsSpec extends ZIOSpecDefault:

  // (served commit, number of skills, rejected commit)
  private def snapshot(live: LiveSkills): UIO[(ObjectId, Int, Option[ObjectId])] =
    live.state.map(state => (state.commit, state.skills.entries.size, state.rejected))

  override def spec =
    suite("LiveSkills")(
      test("follows main, reading files only when it moves"):
        for
          source <- FakeSkillsSource.make(main = good)
          live   <- LiveSkills.make(source)
          _      <- live.refresh.repeatN(2)
          before <- snapshot(live)
          _      <- source.moveMain(fewer)
          _      <- live.refresh.repeatN(2)
          after  <- snapshot(live)
          reads  <- source.reads.get
        yield assertTrue(before == (good, 2, None), after == (fewer, 1, None), reads == Chunk(good, fewer))
      ,
      test("a commit that can't be served is skipped, read once, until main moves"):
        for
          source <- FakeSkillsSource.make(main = good)
          live   <- LiveSkills.make(source)
          _      <- source.moveMain(broken) *> live.refresh.repeatN(2)
          bad    <- snapshot(live)
          _      <- source.moveMain(empty) *> live.refresh
          none   <- snapshot(live)
          _      <- source.moveMain(fewer) *> live.refresh
          fixed  <- snapshot(live)
          reads  <- source.reads.get
        yield assertTrue(
          bad == (good, 2, Some(broken)),
          none == (good, 2, Some(empty)),
          fixed == (fewer, 1, None),
          reads == Chunk(good, broken, empty, fewer),
        )
      ,
      test("main moving back to the served commit clears the rejection"):
        for
          source <- FakeSkillsSource.make(main = good)
          live   <- LiveSkills.make(source)
          _      <- source.moveMain(broken) *> live.refresh
          _      <- source.moveMain(good) *> live.refresh
          state  <- snapshot(live)
        yield assertTrue(state == (good, 2, None))
      ,
      test("a commit whose files can't be fetched is tried again, not rejected"):
        for
          source <- FakeSkillsSource.make(main = good)
          live   <- LiveSkills.make(source)
          _      <- source.moveMain(missing) *> live.refresh.repeatN(1)
          state  <- snapshot(live)
          reads  <- source.reads.get
        yield assertTrue(state == (good, 2, None), reads == Chunk(good, missing, missing))
      ,
      test("starts on the latest release when main can't be served"):
        for
          source <- FakeSkillsSource.make(main = broken, release = fewer)
          live   <- LiveSkills.make(source)
          state  <- snapshot(live)
        yield assertTrue(state == (fewer, 1, Some(broken)))
      ,
      test("fails to start when the release can't be served either"):
        for
          source <- FakeSkillsSource.make(main = broken, release = empty)
          exit   <- LiveSkills.make(source).either
        yield assertTrue(exit.left.exists(_.rejectsCommit))
      ,
      test("polling keeps going, and serving, through an outage"):
        // Loading skills blocks on real files, so give each poll some real time.
        val poll: UIO[Unit] = TestClock.adjust(LiveSkills.PollInterval) *> Live.live(ZIO.sleep(20.millis))
        for
          source <- FakeSkillsSource.make(main = good)
          live   <- LiveSkills.polling(source)
          _      <- source.goDown
          _      <- poll.repeatN(3)
          down   <- snapshot(live)
          _      <- source.moveMain(fewer)
          _      <- (poll *> live.state).repeatUntil(_.commit == fewer)
          up     <- snapshot(live)
        yield assertTrue(down == (good, 2, None), up == (fewer, 1, None))
      ,
      test("a poll that hits a defect is logged at ERROR with its cause, and polling goes on"):
        def levels(entries: Chunk[ZTestLogger.LogEntry]) = entries.map(_.logLevel.label).toSet
        for
          source <- FakeSkillsSource.make(main = good)
          answer <- Ref.make[IO[SkillsError, ObjectId]](source.main)
          flaky   = new SkillsSource:
                      def main: IO[SkillsError, ObjectId] = answer.get.flatten
                      def latestRelease: IO[SkillsError, ObjectId] = source.latestRelease
                      def files(commit: ObjectId): IO[SkillsError, Map[String, Chunk[Byte]]] = source.files(commit)
          live   <- LiveSkills.polling(flaky)
          logged  = ZTestLogger.logOutput.map(_.filter(_.message().startsWith("Checking jamesward/skills failed")))
          // Until this many polls have failed: the clock moves, but a poll runs on its own fiber.
          failed  = (count: Int) => (TestClock.adjust(LiveSkills.PollInterval) *> logged).repeatUntil(_.size >= count)
          _      <- answer.set(ZIO.fail(SkillsError.Fetch(GitError.HttpError(503, "fake"))))
          passes <- failed(1)
          _      <- answer.set(ZIO.dieMessage("boom"))
          dies   <- failed(passes.size + 2).map(_.drop(passes.size + 1))
          _      <- answer.set(ZIO.succeed(fewer))
          _      <- (TestClock.adjust(LiveSkills.PollInterval) *> Live.live(ZIO.sleep(20.millis)) *> live.state).repeatUntil(_.commit == fewer)
        yield assertTrue(levels(passes) == Set("WARN"), levels(dies) == Set("ERROR"), dies.forall(_.cause.isDie))
      ,
      test("files that can't be fetched are WARN when GitHub is down, ERROR when it has no such commit"):
        for
          source <- FakeSkillsSource.make(main = good)
          live   <- LiveSkills.make(source)
          _      <- source.moveMain(missing) *> live.refresh
          logged <- ZTestLogger.logOutput.map(_.filter(_.message().startsWith("Can't serve")).map(_.logLevel.label))
          levels  = List[SkillsError](
                      SkillsError.TimedOut,
                      SkillsError.Fetch(GitError.Transport(java.io.IOException("reset"))),
                      SkillsError.Fetch(GitError.HttpError(503, "fake")),
                      SkillsError.Fetch(GitError.HttpError(404, "fake")),
                      SkillsError.NoSkills,
                    ).map(_.logLevel.label)
        yield assertTrue(logged == Chunk("ERROR"), levels == List("WARN", "WARN", "WARN", "ERROR", "ERROR"))
      ,
      test("the newest release is the highest version, not the last tag"):
        assertTrue(
          SkillsSource.newestRelease(List("skills-0.0.9", "skills-0.0.35", "skills-0.0.10", "other-9.9.9", "skills-1.0")).contains("skills-0.0.35"),
          SkillsSource.newestRelease(Nil).isEmpty,
        )
      ,
    ) @@ timeout(1.minute)
