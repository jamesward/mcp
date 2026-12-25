import FakeSkillsSource.*
import com.jamesward.zio_git.{ObjectId, given}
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
      test("the newest release is the highest version, not the last tag"):
        assertTrue(
          SkillsSource.newestRelease(List("skills-0.0.9", "skills-0.0.35", "skills-0.0.10", "other-9.9.9", "skills-1.0")).contains("skills-0.0.35"),
          SkillsSource.newestRelease(Nil).isEmpty,
        )
      ,
    ) @@ timeout(1.minute)
