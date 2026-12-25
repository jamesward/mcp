import zio.*

import java.nio.file.Paths

/**
 * Checks that this server can serve the skills in a local `skills/` directory:
 * `./sbta "Test/runMain CheckSkills /path/to/skills"`. jamesward/skills' CI runs it, so a skill the server
 * would reject doesn't reach main.
 */
object CheckSkills extends ZIOAppDefault:

  def run =
    for
      args  <- getArgs
      dir   <- ZIO.fromOption(args.headOption).orElseFail("Usage: CheckSkills <skills directory>")
      files <- SkillsSource.directory(Paths.get(dir))
      jars  <- Skills.load(files)
      _     <- Console.printLine(s"${jars.entries.size} skills can be served: ${jars.entries.map(_.uri.value).mkString(", ")}")
    yield ()
