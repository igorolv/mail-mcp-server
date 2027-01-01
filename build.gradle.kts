plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

group = "mail.mcp"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.spring.boot.starter)
    implementation(libs.spring.ai.mcp.server)
    implementation(libs.spring.ai.mcp.server.webmvc)
    implementation(libs.httpclient5)
    implementation(libs.angus.mail)
    implementation(libs.jakarta.mail)
    implementation(libs.lucene.core)
    implementation(libs.lucene.analysis.common)
    implementation(libs.lucene.queryparser)
    implementation(libs.lucene.highlighter)
    implementation(libs.pdfbox)
    implementation(libs.poi.ooxml)
    implementation(libs.poi.scratchpad)
    implementation(libs.onnxruntime)
    implementation(libs.djl.tokenizers)

    testImplementation(libs.spring.boot.starter.test)
}

tasks.jar {
    enabled = false
}

// The version the MCP server reports comes from gradle.properties, or -Pversion on a release.
tasks.processResources {
    val serverVersion = project.version.toString()
    inputs.property("serverVersion", serverVersion)
    filesMatching("application.yml") {
        filter { line: String -> line.replace("@version@", serverVersion) }
    }
}

tasks.bootJar {
    archiveBaseName.set("mail-mcp-server")
    archiveVersion.set("")
    archiveClassifier.set("")
    // WindowsCredential calls CredReadW through the foreign function API.
    manifest {
        attributes("Enable-Native-Access" to "ALL-UNNAMED")
    }
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    systemProperty("mail.mime.decodefilename", "true")
    systemProperty("mail.mime.parameters.strict", "false")
    systemProperty("mail.mime.base64.ignoreerrors", "true")
    systemProperty("mail.mime.contentdisposition.strict", "false")
}

// Use the same entry point as java -jar, including when --args replaces the task arguments.
fun mailCommand(taskName: String, command: String, help: String) {
    tasks.register<JavaExec>(taskName) {
        group = "application"
        description = help
        classpath = sourceSets.main.get().runtimeClasspath
        mainClass.set("mail.mcp.MailMcpServerApplication")
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) })
        doFirst { setArgs(listOf(command) + args.orEmpty()) }
    }
}

mailCommand("mailReprocess", "mail-reprocess", "Reprocesses one connection's local MIME files")
mailCommand("mailReindex", "mail-reindex", "Rebuilds one connection's local search index")
mailCommand("mailSync", "mail-sync", "Synchronizes one mailbox into local storage (run by the user only)")
