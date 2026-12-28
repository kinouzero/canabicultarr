plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("app.cash.sqldelight")
}

kotlin {
    jvm()
    androidLibrary {
        namespace = "app.canabicultarr.engine"
        compileSdk = 36
        minSdk = 26
    }

    listOf(macosArm64(), iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.staticLib { baseName = "canabicultarr" }
    }
    listOf(linuxX64(), linuxArm64(), mingwX64()).forEach { target ->
        target.binaries.sharedLib {
            baseName = "canabicultarr"
            val sqlite = rootProject.layout.buildDirectory.file("sqlite/${target.name}/libsqlite3.a")
            linkerOpts("-L" + sqlite.get().asFile.parent)
            linkTaskProvider.configure { inputs.file(sqlite) }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("dev.whyoleg.cryptography:cryptography-provider-optimal:0.6.0")
            implementation("app.cash.sqldelight:runtime:2.4.1")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            implementation("io.ktor:ktor-client-core:3.6.3")
            implementation("org.jetbrains.kotlinx:kotlinx-io-core:0.9.3")
        }
        nativeMain.dependencies {
            implementation("app.cash.sqldelight:native-driver:2.4.1")
        }
        linuxMain.dependencies {
            implementation("io.ktor:ktor-client-curl:3.6.3")
        }
        getByName("mingwX64Main").dependencies {
            implementation("io.ktor:ktor-client-winhttp:3.6.3")
        }
        appleMain.dependencies {
            implementation("io.ktor:ktor-client-darwin:3.6.3")
        }
        androidMain.dependencies {
            implementation("io.ktor:ktor-client-android:3.6.3")
            implementation("app.cash.sqldelight:android-driver:2.4.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.get().resources.srcDir("../../backend/tests/Fixtures/native")
        jvmTest.dependencies {
            implementation("app.cash.sqldelight:sqlite-driver:2.4.1")
            implementation("io.ktor:ktor-client-mock:3.6.3")
        }
    }
}

sqldelight {
    databases {
        create("ProfileDatabase") {
            deriveSchemaFromMigrations.set(true)
            packageName.set("app.canabicultarr.db")
        }
    }
}
