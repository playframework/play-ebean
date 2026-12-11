/*
 * Copyright (C) from 2022 The Play Framework Contributors <https://github.com/playframework>, 2011-2021 Lightbend Inc. <https://www.lightbend.com>
 */

package play.ebean.sbt

import java.net.URLClassLoader
import java.nio.file.Files
import io.ebean.enhance.Transformer
import io.ebean.enhance.ant.OfflineFileTransform
import play.sbt.PluginCompat
import sbt.Keys._
import sbt.internal.inc.FarmHash
import sbt.internal.inc.LastModified
import sbt.internal.inc.Stamper
import sbt.AutoPlugin
import sbt.Compile
import sbt.Def
import sbt.Task
import sbt.inConfig
import sbt.settingKey
import sbt.taskKey
import xsbti.FileConverter
import xsbti.VirtualFileRef
import xsbti.compile.CompileResult
import xsbti.compile.analysis.Stamp
import sbt._

object PlayEbean extends AutoPlugin {

  object autoImport {
    @transient
    val playEbeanModels  = taskKey[Seq[String]]("The packages that should be searched for ebean models to enhance.")
    val playEbeanVersion =
      settingKey[String]("The version of Play ebean that should be added to the library dependencies.")
    val playEbeanDebugLevel = settingKey[Int](
      "The debug level to use for the ebean agent. The higher, the more debug is output, with 9 being the most. -1 turns debugging off."
    )
    @transient
    val playEbeanAgentArgs = taskKey[Map[String, String]]("The arguments to pass to the agent.")
  }

  import autoImport._

  override def trigger = noTrigger

  override def projectSettings: Seq[Def.Setting[?]] = inConfig(Compile)(scopedSettings) ++ unscopedSettings

  def scopedSettings: Seq[Def.Setting[?]] =
    Seq(
      playEbeanModels    := PluginCompat.uncached { configuredEbeanModels.value },
      manipulateBytecode := PluginCompat.uncached { ebeanEnhance.value },
      // sbt 2 / Play can reach compiled classes through these tasks without running compile first,
      // so make them trigger enhancement too.
      products := {
        manipulateBytecode.value
        products.value
      },
      productDirectories := {
        manipulateBytecode.value
        productDirectories.value
      },
      exportedProducts := PluginCompat.uncached {
        manipulateBytecode.value
        exportedProducts.value
      },
      fullClasspath := PluginCompat.uncached {
        manipulateBytecode.value
        fullClasspath.value
      }
    )

  def unscopedSettings: Seq[Def.Setting[?]] =
    Seq(
      playEbeanDebugLevel := -1,
      playEbeanAgentArgs  := Map("debug" -> playEbeanDebugLevel.value.toString),
      playEbeanVersion    := readResourceProperty("play-ebean.version.properties", "play-ebean.version"),
      // Test tasks need the already-enhanced main classes on their classpath, otherwise sbt 2
      // can run tests against non-enhanced entities even though Compile / manipulateBytecode exists.
      Test / dependencyClasspath := PluginCompat.uncached {
        (Compile / manipulateBytecode).value
        (Test / dependencyClasspath).value
      },
      Test / fullClasspath := PluginCompat.uncached {
        (Compile / manipulateBytecode).value
        (Test / fullClasspath).value
      },
      libraryDependencies ++=
        Seq(
          "org.playframework" %% "play-ebean"   % playEbeanVersion.value,
          "org.glassfish.jaxb" % "jaxb-runtime" % "4.0.10"
        )
    )

  // This is replacement of old Stamp `Exists` representation
  private final val notPresent = "absent"

  /**
   * Turns the configured models into the packages the enhancer processes: packages (`models.*` or `models`) as they
   * are, and single classes (`models.Task`) via their package. Entries without compiled classes (e.g. packages not
   * existing yet, or provided by a dependency) are skipped, because the enhancer fails for them.
   */
  private def packagesToEnhance(models: Seq[String], classes: File): Seq[String] = {
    def isPackage(name: String) = new File(classes, name.replace('.', '/')).isDirectory
    models
      .map(_.trim)
      .flatMap { model =>
        // Like the enhancer, ignore a trailing ".*" or ".**"
        val pkg = model.stripSuffix("*").stripSuffix("*").stripSuffix(".")
        if (isPackage(pkg)) Some(pkg)
        else if (pkg == model && model.contains('.')) Some(model.substring(0, model.lastIndexOf('.'))).filter(isPackage)
        else None
      }
      .distinct
  }

  /**
   * Turns the class files below the packages that are links into regular files, because the enhancer rewrites class
   * files in place: sbt 2 restores the class files of a cached compile as links into its cache, which must not be
   * written to (read-only since sbt 2.0.10 and 2.1.0-RC1, see https://github.com/sbt/sbt/issues/10036).
   */
  private def copyLinkedClassFiles(packages: Seq[String], classes: File): Unit =
    packages.foreach { pkg =>
      (new File(classes, pkg.replace('.', '/')) ** "*.class").get().map(_.toPath).filter(Files.isSymbolicLink).foreach {
        link =>
          val bytes = Files.readAllBytes(link)
          Files.delete(link)
          Files.write(link, bytes)
      }
    }

  def ebeanEnhance: Def.Initialize[Task[CompileResult]] =
    Def.task {

      val deps            = dependencyClasspath.value
      val classes         = classDirectory.value
      val result          = manipulateBytecode.value
      val agentArgs       = playEbeanAgentArgs.value
      val analysis        = result.analysis.asInstanceOf[sbt.internal.inc.Analysis]
      val agentArgsString = agentArgs.map { case (key, value) => s"$key=$value" }.mkString(";")
      val converter       = fileConverter.value
      val models          = playEbeanModels.value

      val originalContextClassLoader = Thread.currentThread.getContextClassLoader

      try {
        implicit val fileConverterCompat: FileConverter = converter
        val classpath                                   =
          (deps.map(dep => PluginCompat.toNioPath(dep.data).toUri.toURL).toVector :+ classes.toURI.toURL)
            .toArray[java.net.URL]
        val classLoader = new URLClassLoader(classpath, null)

        Thread.currentThread.setContextClassLoader(classLoader)

        val transformer   = new Transformer(classLoader, agentArgsString)
        val fileTransform = new OfflineFileTransform(transformer, classLoader, classes.getAbsolutePath)

        val packages = packagesToEnhance(models, classes)
        // An empty list would make the enhancer process all classes
        if (packages.nonEmpty) {
          copyLinkedClassFiles(packages, classes)
          fileTransform.process(packages.mkString(","))
        }

      } finally {
        Thread.currentThread.setContextClassLoader(originalContextClassLoader)
      }

      val allProducts = analysis.relations.allProducts

      /**
       * Updates stamp of product (class file) by preserving the type of a passed stamp. This way any stamp incremental
       * compiler chooses to use to mark class files will be supported.
       */
      def updateStampForClassFile(fileRef: VirtualFileRef, stamp: Stamp): Stamp =
        stamp match {
          case _: LastModified => Stamper.forLastModifiedP(converter.toPath(fileRef))
          case _: FarmHash     => Stamper.forFarmHashP(converter.toPath(fileRef))
        }

      // Since we may have modified some of the products of the incremental compiler, that is, the compiled template
      // classes and compiled Java sources, we need to update their timestamps in the incremental compiler, otherwise
      // the incremental compiler will see that they've changed since it last compiled them, and recompile them.
      val updatedAnalysis = analysis.copy(stamps = allProducts.foldLeft(analysis.stamps) { (stamps, classFile) =>
        val existingStamp = stamps.product(classFile)
        if (existingStamp.writeStamp == notPresent) {
          throw new java.io.IOException(
            "Tried to update a stamp for class file that is not recorded as "
              + s"product of incremental compiler: $classFile"
          )
        }

        stamps.markProduct(classFile, updateStampForClassFile(classFile, existingStamp))
      })

      result.withAnalysis(updatedAnalysis)
    }

  private def configuredEbeanModels =
    Def.task {
      import java.util.{ List => JList }
      import java.util.{ Map => JMap }

      import collection.JavaConverters._

      // Creates a classloader with all the dependencies and all the resources, from there we can use the play ebean
      // code to load the config as it would be loaded in production
      def withClassLoader[T](block: ClassLoader => T): T = {
        val converter                                   = fileConverter.value
        implicit val fileConverterCompat: FileConverter = converter
        val classpath                                   =
          unmanagedResourceDirectories.value.map(_.toURI.toURL) ++
            dependencyClasspath.value.map(dep => PluginCompat.toNioPath(dep.data).toUri.toURL)
        val classLoader = new URLClassLoader(classpath.toArray[java.net.URL], null)
        try {
          block(classLoader)
        } catch {
          case e: Exception =>
            // Since we're about to close the classloader, we can't risk any classloading that the thrown exception may
            // do when we later interrogate it, so instead we create a new exception here, with the old exceptions message
            // and stack trace
            def clone(t: Throwable): RuntimeException = {
              val cloned = new RuntimeException(s"${t.getClass.getName}: ${t.getMessage}")
              cloned.setStackTrace(t.getStackTrace)
              if (t.getCause != null) {
                cloned.initCause(clone(t.getCause))
              }
              cloned
            }

            throw clone(e)
        } finally {
          classLoader.close()
        }
      }

      withClassLoader { classLoader =>
        val configLoader = classLoader
          .loadClass("play.db.ebean.ModelsConfigLoader")
          .asSubclass(classOf[java.util.function.Function[ClassLoader, JMap[String, JList[String]]]])
        val config = configLoader.getDeclaredConstructor().newInstance().apply(classLoader)

        if (config.isEmpty) {
          Seq("models.*")
        } else {
          config.asScala.flatMap(_._2.asScala).toSeq.distinct
        }
      }
    }

  private def readResourceProperty(resource: String, property: String): String = {
    val props  = new java.util.Properties
    val stream = getClass.getClassLoader.getResourceAsStream(resource)
    try {
      props.load(stream)
    } catch {
      case _: Exception =>
    } finally {
      if (stream ne null) stream.close()
    }
    props.getProperty(property)
  }
}
