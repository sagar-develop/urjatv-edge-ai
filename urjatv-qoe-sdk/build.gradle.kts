plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

group = "com.urjalabs.tv"
version = "0.2.0"

android {
    namespace = "com.urjalabs.tv.edgeai"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures {
        aidl = true
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    api(libs.androidx.media3.exoplayer)
    api(libs.androidx.media3.datasource)
    api(libs.androidx.media3.hls)
    api(libs.androidx.media3.common)
    testImplementation(libs.junit)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.urjalabs.tv"
                artifactId = "urjatv-qoe-sdk"
                version = "0.2.0"

                pom {
                    name.set("UrjaTV-EdgeAI QoE SDK")
                    description.set("Android TV / Set-Top Box Platform Telemetry, Linux Kernel Diagnostics & ARM NEON INT8 Preemptive Media3 ABR SDK")
                    url.set("https://github.com/sagar-develop/urjatv-edge-ai")
                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        }
                    }
                    developers {
                        developer {
                            id.set("sagar-develop")
                            name.set("Sagar Gupta")
                        }
                    }
                    scm {
                        connection.set("scm:git:https://github.com/sagar-develop/urjatv-edge-ai.git")
                        url.set("https://github.com/sagar-develop/urjatv-edge-ai")
                    }
                }
            }
        }
        repositories {
            maven {
                name = "Staging"
                url = uri(layout.buildDirectory.dir("staging-maven"))
            }
        }
    }
}
