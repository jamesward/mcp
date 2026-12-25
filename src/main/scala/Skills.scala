import com.jamesward.ziohttp.mcp.*
import zio.*

import java.nio.file.{Files, Path}
import java.util.Comparator

object Skills:

  // Served as skill://jamesward/skills/<name>/SKILL.md, the SkillsJars layout for github.com/jamesward/skills.
  private val Namespace = "jamesward/skills"

  /**
   * Loads the files of a `skills/` directory (through a temporary directory, since the library reads a
   * SkillsJar's layout). Fails when any skill can't be served (bad frontmatter or over the size limits),
   * so a broken skill is noticed instead of silently disappearing.
   */
  def load(files: Map[String, Chunk[Byte]]): IO[SkillsError, McpSkillsJars] =
    ZIO.scoped:
      for
        dir  <- tempDir
        _    <- write(dir.resolve(McpSkillsJars.ResourcePrefix).resolve(Namespace), files)
        jars <- McpSkillsJars.load(Chunk(dir)).refineToOrDie[java.io.IOException].mapError(SkillsError.Io(_))
        _    <- ZIO.fail(SkillsError.NotServable(jars.skipped)).when(jars.skipped.nonEmpty)
        _    <- ZIO.fail(SkillsError.NoSkills).when(jars.entries.isEmpty)
      yield jars

  private val tempDir: ZIO[Scope, SkillsError, Path] =
    ZIO.acquireRelease(ZIO.attemptBlockingIO(Files.createTempDirectory("skills")).mapError(SkillsError.Io(_))): dir =>
      ZIO.attemptBlockingIO:
        val stream = Files.walk(dir)
        try stream.sorted(Comparator.reverseOrder()).forEach(Files.delete)
        finally stream.close()
      .ignoreLogged

  private def write(root: Path, files: Map[String, Chunk[Byte]]): IO[SkillsError, Unit] =
    ZIO.foreachDiscard(files): (name, bytes) =>
      val file = root.resolve(name).normalize()
      if !file.startsWith(root) then ZIO.dieMessage(s"Skill file outside the skills directory: $name")
      else
        ZIO.attemptBlockingIO:
          Files.createDirectories(file.getParent)
          Files.write(file, bytes.toArray)
        .unit.mapError(SkillsError.Io(_))
