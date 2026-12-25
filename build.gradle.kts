import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar

plugins {
    kotlin("jvm") version "2.4.20" apply false
    id("org.jetbrains.dokka") version "2.2.0" apply false
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}

// group and version: gradle.properties (a release passes -Pversion=X.Y.Z)

// The libraries published as dev.mooner.neonjs:<module> to the GitHub Pages repository and, for some releases, Maven
// Central (docs/RELEASING.md); the CLI and the Test262 runner are not published.
val publishedModules = setOf("neon-vm", "neonjs-core", "neonjs-intl", "neonjs-net", "neonjs-node", "neonjs-android", "neonjs-android-d8", "neonjs-lint")

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")

    repositories {
        mavenCentral()
    }

    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(25)
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
            // `when` and chains of `is` as instanceof tests, not invokedynamic: D8 makes a loop over Class.isInstance of a
            // typeSwitch, which took 37% of a matrix product on ART
            freeCompilerArgs.addAll("-Xwhen-expressions=inline", "-Xjdk-release=21", "-Xno-call-assertions", "-Xno-param-assertions", "-Xno-receiver-assertions")
        }
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
    }

    // The engine's classes that have a static initializer, listed for Agent to initialize before any script runs on
    // ART (dev/mooner/neonjs/preinit/<module>.list): there a StackOverflowError inside one leaves the class unusable
    // for the process (docs/SECURITY.md, "Class initialization")
    if (name == "neon-vm" || name == "neonjs-core") {
        val moduleName = name
        val listRoot = layout.buildDirectory.dir("generated/preinit")
        val compiled = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin").flatMap { it.destinationDirectory }
        val preinitList = tasks.register("preinitList") {
            inputs.files(compiled)
            outputs.dir(listRoot)
            doLast {
                val root = compiled.get().asFile
                val names = root.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                    .filter { f -> f.readBytes().let { b -> String(b, Charsets.ISO_8859_1).contains("<clinit>") } }
                    .map { it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.') }
                    .sorted().toList()
                val out = listRoot.get().file("dev/mooner/neonjs/preinit/$moduleName.list").asFile
                out.parentFile.mkdirs()
                out.writeText(names.joinToString("\n", postfix = "\n"))
            }
        }
        extensions.configure<SourceSetContainer> {
            named("main") { resources.srcDir(preinitList.map { listRoot }) }
        }
    }

    if (name in publishedModules) {
        apply(plugin = "org.jetbrains.dokka")
        apply(plugin = "com.vanniktech.maven.publish")

        extensions.configure<MavenPublishBaseExtension> {
            // an empty javadoc jar satisfies Central and keeps releases within its monthly size quota; the Dokka HTML
            // goes to GitHub Pages instead
            configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
            // uploads and validates a deployment; it goes public when published on central.sonatype.com
            publishToMavenCentral()
            signAllPublications()

            pom {
                // neonjs-android-d8 -> "NeonJS Android D8"
                name.set(project.name.split('-').joinToString(" ") { if (it == "neonjs") "NeonJS" else it.replaceFirstChar(Char::uppercaseChar) })
                description.set(provider { project.description })
                url.set("https://github.com/mooner1022/neon-js")
                inceptionYear.set("2026")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("mooner1022")
                        name.set("mooner1022")
                        url.set("https://github.com/mooner1022")
                    }
                }
                scm {
                    url.set("https://github.com/mooner1022/neon-js")
                    connection.set("scm:git:git://github.com/mooner1022/neon-js.git")
                    developerConnection.set("scm:git:ssh://git@github.com/mooner1022/neon-js.git")
                }
            }
        }

        // publishAllPublicationsToPagesRepository writes a Maven repository into -PpagesRepo=<dir> (the gh-pages
        // checkout's maven/ directory in the Release workflow), merging the versions already there
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "pages"
                    url = rootProject.file(findProperty("pagesRepo") ?: "build/pages-maven").toURI()
                }
            }
        }

        // the license and the third-party notices travel with the classes (Android builds leave these paths out)
        tasks.named<Jar>("jar") {
            from(rootProject.files("LICENSE", "NOTICE")) { into("META-INF") }
        }
    }
}
