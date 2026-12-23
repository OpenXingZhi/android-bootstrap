plugins {
    `java-platform`
    `maven-publish`
}

description = "Bill of Materials for XingZhi JVM and Android libraries"

dependencies {
    constraints {
        api("com.xingzhi:android-bootstrap:${rootProject.version}")
        api("com.xingzhi:remote-config:2.2.0")
        api("com.xingzhi:license:2.0.0")
        api("com.xingzhi:trusted-time:1.2.0")
        api("com.xingzhi:rfid-codec:2.2.0")
        api("com.xingzhi:api:1.1.1")
        api("com.xingzhi.circulation:sip-library:2.11.18")
    }
}

publishing {
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/OpenXingZhi/android-bootstrap")
            credentials {
                username = providers.gradleProperty("GitHubPackagesUsername")
                    .orElse(providers.environmentVariable("GITHUB_ACTOR"))
                    .getOrElse("")
                password = providers.gradleProperty("GitHubPackagesPassword")
                    .orElse(providers.environmentVariable("GITHUB_TOKEN"))
                    .getOrElse("")
            }
        }
    }
    publications {
        create<MavenPublication>("bom") {
            artifactId = "xingzhi-bom"
            from(components["javaPlatform"])
            pom {
                name.set("XingZhi BOM")
                description.set(project.description)
                url.set("https://github.com/OpenXingZhi/android-bootstrap")
                licenses {
                    license {
                        name.set("Apache License 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }
                scm {
                    url.set("https://github.com/OpenXingZhi/android-bootstrap")
                    connection.set("scm:git:https://github.com/OpenXingZhi/android-bootstrap.git")
                }
            }
        }
    }
}
