plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.protobuf)
}

val oalBuilderUnsigned = providers.gradleProperty("oalBuilderUnsigned").orNull == "true"
val useAospTestkey = providers.gradleProperty("aospTestkey").orNull == "true"
val buildAbis = providers.gradleProperty("abis").orElse("arm64-v8a,x86_64")
    .get().split(',').map(String::trim).filter(String::isNotEmpty)
require(buildAbis.isNotEmpty() && buildAbis.all { it in setOf("arm64-v8a", "x86_64") }) {
    "abis must contain arm64-v8a and/or x86_64"
}

android {
    namespace = "com.leaplink.app"
    compileSdk = 36

    defaultConfig {
        applicationId = findProperty("appId") as? String ?: "com.leaplink.app"
        minSdk = 30 // Android 11: cobre LeapOS em API 30 ou 32 (12L)
        targetSdk = 36
        // -PoalAutoVersionCode=true (builds de teste): o código sobe sozinho a cada build,
        // um por minuto desde 01/01/2026, acima das versões oficiais (0.4.0i = 2004000900),
        // para instalar por cima sem desinstalar. Um -PoalVersionCode explícito tem prioridade.
        val autoVersionCode = (findProperty("oalAutoVersionCode") as? String)?.toBoolean() == true
        versionCode = (findProperty("oalVersionCode") as? String)?.toIntOrNull()
            ?: if (autoVersionCode) {
                val minutes = (System.currentTimeMillis() - 1_767_225_600_000L) / 60_000L // desde 2026-01-01 UTC
                (2_004_100_000L + minutes).toInt().also { logger.lifecycle("LeapLink versionCode automático: $it") }
            } else 2004000900
        versionName = (findProperty("oalVersionName") as? String) ?: "0.4.0i"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Destino dos diagnosticos enviados pelo app. Embutido no build para o
        // testador nao ter de digitar URL nem token na central; o token nao e
        // segredo (viaja dentro do APK), serve para manter varredor aleatorio
        // fora do endpoint. Trocavel por -PleapLogUrl / -PleapLogToken.
        buildConfigField("String", "LOG_ENDPOINT",
            "\"${findProperty("leapLogUrl") as? String ?: "https://leapbrasil.club/leaplog/ingest"}\"")
        buildConfigField("String", "LOG_TOKEN",
            "\"${findProperty("leapLogToken") as? String ?: ""}\"")
        // Doações Pix ao JailLeap (aba Sobre). O app só fala com este servidor;
        // a credencial do Mercado Pago fica nele (server/doacao). -PleapDonationUrl.
        buildConfigField("String", "DONATION_ENDPOINT",
            "\"${findProperty("leapDonationUrl") as? String ?: "https://leapbrasil.club/doacao"}\"")
        // Ativação por VIN (servidor leapativa). O APK não carrega mais identidade
        // MFi nem lista de VINs: a licença e a chave de acessório vêm do servidor no
        // primeiro uso. Nada aqui é segredo forte — o selo é barreira fraca e a chave
        // da CA é pública. -PleapAtivaEndpoint / -PleapAtivaSeal / -PleapAtivaCaSpki.
        buildConfigField("String", "LEAPATIVA_ENDPOINT",
            "\"${findProperty("leapAtivaEndpoint") as? String ?: "https://leapbrasil.club/leapativa"}\"")
        buildConfigField("String", "LEAPATIVA_SEAL",
            "\"${findProperty("leapAtivaSeal") as? String ?: ""}\"")
        buildConfigField("String", "LEAPATIVA_CA_SPKI",
            "\"${findProperty("leapAtivaCaSpki") as? String ?: ""}\"")

        ndk {
            abiFilters += buildAbis
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release"
                )
            }
        }
    }

    signingConfigs {
        if (useAospTestkey) {
            create("aospTestkey") {
                val testKeystore = rootProject.file("secrets/aosp-testkey.p12")
                require(testKeystore.isFile) {
                    "Run scripts/setup-aosp-testkey.sh before building with -PaospTestkey=true"
                }
                storeFile = testKeystore
                storeType = "PKCS12"
                storePassword = "android"
                keyAlias = "aosp-testkey"
                keyPassword = "android"
            }
        }
        create("release") {
            val keystoreFile = rootProject.file("secrets/upload-key.jks")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = System.getenv("UPLOAD_STORE_PASSWORD") ?: ""
                keyAlias = System.getenv("UPLOAD_KEY_ALIAS") ?: "upload"
                keyPassword = System.getenv("UPLOAD_KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        debug {
            if (useAospTestkey) signingConfig = signingConfigs.getByName("aospTestkey")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (!oalBuilderUnsigned) {
                signingConfig = signingConfigs.getByName(if (useAospTestkey) "aospTestkey" else "release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // NDK build for aasdk JNI
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "28.2.13676358"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        // CarAppActivity is from androidx.car.app and does extend Activity,
        // but lint can't resolve it through the library's class hierarchy.
        disable += "Instantiatable"
    }
}


protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:4.29.3"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    // Core
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.activity.compose)

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // Navigation
    implementation(libs.navigation.compose)

    // DataStore
    implementation(libs.datastore.preferences)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Car App Library (cluster navigation)
    implementation(libs.car.app)
    implementation(libs.car.app.automotive)

    // MediaSession for AAOS integration
    implementation(libs.media)

    // Protobuf (AA wire protocol for direct mode)
    implementation(libs.protobuf.javalite)

    // Conscrypt (TLS provider for AA SSL handshake)
    implementation(libs.conscrypt.android)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    // Primitivas X25519/Ed25519 e fallback ChaCha do núcleo CarPlay do DiPlay, sem
    // registrar provider global. Os testes herdam do implementation — inclusive a
    // bancada (CarPlayBenchTest), cujo CertificateFactory precisa do BC porque o do
    // JDK recusa o emissor vazio que o lockdown do iOS exige.
    implementation(libs.bouncycastle.prov)
    // CarPlay sem fio: anuncia o _airplay._tcp e acha o _carplay-ctrl._tcp do iPhone
    // na interface do Wi-Fi Direct, como o DiPlay (CarPlayBonjour).
    implementation(libs.jmdns)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
}
