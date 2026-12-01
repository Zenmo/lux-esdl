
plugins {
    `java-library`
}

group = "energy.lux.esdl"
version = "dev"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.versions.java.get())
    }
}

repositories {
    mavenCentral()
    maven {
        url = uri("https://ci.hesi.energy/artifactory/libs-release-local")
    }
    maven {
        url = uri("https://maven.pkg.github.com/zenmo/timeseries")
        credentials {
            username = "erikvv"
            // token with no special privileges, just to read a public package
            password = listOf(
                "github",
                "pat",
                "11AANKZZI03L0gJOmv0NFP",
                "Zg6LweIfRMLJv7pYkNg1a70F1DHchMLvlftrxpqDp1AB3FULMDL0JvJcZyK",
            ).joinToString("_")
        }
    }

    // The LUX Loader brings these: com.zenmo:bag and vallum, and the geotools that bag needs.
    maven {
        url = uri("https://maven.pkg.github.com/zenmo/lux-data-portal")
        content { includeGroup("com.zenmo") }
        credentials {
            username = "erikvv"
            // token with no special privileges, just to read a public package
            password = listOf(
                "github",
                "pat",
                "11AANKZZI03L0gJOmv0NFP",
                "Zg6LweIfRMLJv7pYkNg1a70F1DHchMLvlftrxpqDp1AB3FULMDL0JvJcZyK",
            ).joinToString("_")
        }
    }
    exclusiveContent {
        forRepository { maven("https://repo.osgeo.org/repository/release/") }
        filter {
            includeGroupAndSubgroups("org.geotools")
            includeGroupAndSubgroups("it.geosolutions")
            includeGroup("javax.media")
        }
    }
}

/**
 * The interpreter that generate_pv_profiles.py runs in, which has to have pvlib installed.
 * See core/src/main/resources/pv/requirements.txt.
 *
 * Set luxPythonExecutable in gradle.properties. Without it the loader falls back to `python`
 * on the PATH, which on Windows is usually the Microsoft Store stub rather than a real
 * interpreter. Forwarded explicitly because Gradle runs tests and applications in a forked JVM,
 * which does not inherit the system properties of the Gradle daemon.
 */
val luxPythonExecutable = providers.gradleProperty("luxPythonExecutable")

// The LUX Loader finds its default profiles and averages relative to the working directory,
// so the tests and the export run from the lux2 checkout.
val lux2Directory = rootDir.resolve("../lux2")

dependencies {
    implementation("energy.lux:Engine:local")
    implementation("energy.lux:Loader:local")
    implementation("org.slf4j:slf4j-api:2.0.18")
    // Only for running exportScenario from Gradle.
    runtimeOnly("ch.qos.logback:logback-classic:1.5.6")

    // Used to come in with the AnyLogic jars; the LUX Loader does not export them.
    implementation("org.apache.poi:poi-ooxml:5.2.5")
    implementation("org.apache.commons:commons-math3:3.6.1")
    implementation("com.google.code.findbugs:jsr305:3.0.2")

    implementation("nl.tno.esdl:esdl:2.26.5")
    implementation("org.eclipse.emf:org.eclipse.emf.common:2.45.0")
    implementation("org.eclipse.emf:org.eclipse.emf.ecore:2.42.0")
    implementation("org.eclipse.emf:org.eclipse.emf.ecore.xmi:2.40.0")
    implementation("com.zenmo:timeseries:0.0.1")
    // Reads the settings that the decorator writes as JSON into descriptions.
    implementation("tools.jackson.core:jackson-databind:3.2.2")


    //testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("ch.qos.logback:logback-classic:1.5.6")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    compileOnly("org.projectlombok:lombok:1.18.42")
    annotationProcessor("org.projectlombok:lombok:1.18.42")
}

// Runs one scenario headlessly and writes the two Excel exports, replacing the manual
// export from the AnyLogic results UI. Pick the scenario in ScenarioExport.
tasks.register<JavaExec>("exportScenario") {
    group = "application"
    description = "Run a scenario end to end and export its electricity profiles to Excel."
    mainClass.set("energy.lux.esdl.core.export.ScenarioExport")
    classpath = sourceSets.main.get().runtimeClasspath
    maxHeapSize = "8g"
    workingDir = lux2Directory
    systemProperty("lux.esdlDirectory", rootDir.resolve("esdl-app/data_ProjectTemplate").canonicalPath)
    systemProperty("lux.exportDirectory", layout.buildDirectory.dir("exports").get().asFile.path)
    systemProperty("scenario", (project.findProperty("scenario") ?: "") as String)
    luxPythonExecutable.orNull?.let { systemProperty("lux.pythonExecutable", it) }
}

// Runs the ESDLs of a national scenario one after the other, each on the price the one before it left.
// ./gradlew exportNationalScenario -PscenarioKey=km_hoog_tou
//   -Ppockets=1,3           only these pockets; all of them by default
//   -PfollowOn=<curve csv>  (absolute path) start from the end price of this curve instead of the day-ahead price
//   -PchainOutput=<folder>  (absolute path) where the results go; a chain of other ESDLs needs a folder of its own
//   -PchainOrder=<csv>      (absolute path) run the ESDLs in the order of this file (position,pocket,archetype)
//                           instead of the shuffle with the fixed seed, e.g. to run several scenarios in one order
tasks.register<JavaExec>("exportNationalScenario") {
    group = "application"
    description = "Run the ESDLs of a national scenario as a chain and export their results and price curves."
    mainClass.set("energy.lux.esdl.core.export.NationalScenarioExport")
    classpath = sourceSets.main.get().runtimeClasspath
    maxHeapSize = "8g"
    workingDir = lux2Directory
    systemProperty("scenarioKey", (project.findProperty("scenarioKey") ?: "") as String)
    systemProperty("pockets", (project.findProperty("pockets") ?: "") as String)
    systemProperty("followOn", (project.findProperty("followOn") ?: "") as String)
    systemProperty("chainOutput", (project.findProperty("chainOutput") ?: "") as String)
    systemProperty("chainOrder", (project.findProperty("chainOrder") ?: "") as String)
    systemProperty("lux.nationalScenarioDirectory", rootDir.resolve("../ISIE/Scenarios/National Scenario").canonicalPath)
    luxPythonExecutable.orNull?.let { systemProperty("lux.pythonExecutable", it) }
}

// Turns the electricity profiles of an ESDL into the normalized shape that the loader reads.
// ./gradlew normalizeEsdl -PesdlIn=<input.esdl> -PesdlOut=<output.esdl>   (absolute paths)
tasks.register<JavaExec>("normalizeEsdl") {
    group = "application"
    description = "Normalize the electricity demand profiles of an ESDL file."
    mainClass.set("energy.lux.esdl.core.tools.NormalizeEsdl")
    classpath = sourceSets.main.get().runtimeClasspath
    maxHeapSize = "8g"
    val inputFile = project.findProperty("esdlIn") as String?
    val outputFile = project.findProperty("esdlOut") as String?
    if (inputFile != null && outputFile != null) {
        args(inputFile, outputFile)
    }
}

tasks.test {
    useJUnitPlatform()
    workingDir = lux2Directory
    // The decorated congestion ESDL files are ~68 MB of XML and do not fit in 2g once EMF has parsed them.
    maxHeapSize = "8g"
    // Loading an ESDL that describes PV generates its production profiles with pvlib.
    luxPythonExecutable.orNull?.let { systemProperty("lux.pythonExecutable", it) }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
