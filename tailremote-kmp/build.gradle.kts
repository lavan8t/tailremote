plugins {
    kotlin("multiplatform") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    kotlin("plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.12.2"
    id("com.bitsycore.compose-desktop-native.bridge")
}

kotlin {
    linuxX64 {
        compilations.getByName("main") {
            cinterops {
                val tailremote_linux by creating {
                    defFile(project.file("src/nativeInterop/cinterop/tailremote_linux.def"))
                    includeDirs(project.file("native"))
                }
            }
        }
        binaries.executable {
            linkerOpts(
                "-L/lib64", "-L/usr/lib64",
                "-L${projectDir}/native/build",
                "-Wl,-rpath,\$ORIGIN",
                "-Wl,-rpath,${projectDir}/native/build",
                "-Wl,--as-needed",
                "-ltailremote_linux",
                "-Wl,--allow-shlib-undefined",
                "-Wl,--gc-sections",
                "-Wl,-s",
            )
        }
    }

    sourceSets {
        commonMain.dependencies {
            val compose = composeDesktopNative.compose
            implementation("org.jetbrains.compose.runtime:runtime:${composeDesktopNative.composeRuntime}")
            implementation("org.jetbrains.compose.ui:ui:$compose")
            implementation("org.jetbrains.compose.ui:ui-graphics:$compose")
            implementation("org.jetbrains.compose.ui:ui-text:$compose")
            implementation("org.jetbrains.compose.ui:ui-unit:$compose")
            implementation("org.jetbrains.compose.foundation:foundation:$compose")
            implementation("org.jetbrains.compose.foundation:foundation-layout:$compose")
            implementation("org.jetbrains.compose.animation:animation:$compose")
            implementation("org.jetbrains.compose.components:components-resources:$compose")
            implementation("org.jetbrains.compose.material3:material3:${composeDesktopNative.composeMaterial3}")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
        nativeMain.dependencies {
            implementation("com.bitsycore.compose:desktop-native-window:${composeDesktopNative.version}")
        }
    }
}

compose.resources {
    packageOfResClass = "com.tailremote.generated.resources"
}

compose.desktop {
    native {
        entryPoint = "com.tailremote.main"
        fonts {
            bundleNotoSans.set(false)
            bundleNotoSansItalic.set(false)
            bundleNotoSansMono.set(false)
        }
    }
}
