plugins {
    id("com.android.application")
    id("kotlin-android")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    namespace = "at.sciens.petzval_studio"
    compileSdk = 34
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Some renderer / Javalin deps use Java 9+ APIs that need to be
        // desugared down to older Android levels.
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = JavaVersion.VERSION_17.toString()
    }

    defaultConfig {
        applicationId = "at.sciens.petzval_studio"
        // minSdk 26 (Android 8.0). Jetty 11.x (Javalin's backing server)
        // uses bytecode features the dexer rejects below 26. Note 20 5G
        // ships Android 12, so 26 is well within reach.
        minSdk = 26
        targetSdk = 34
        versionCode = flutter.versionCode
        versionName = flutter.versionName
        // multidex needed: backend deps add well past 64K methods.
        multiDexEnabled = true
    }

    // Note 20 5G is arm64-v8a. Drop other ABIs at packaging time to keep the APK small.
    packaging {
        jniLibs {
            excludes += listOf(
                "lib/armeabi-v7a/**",
                "lib/x86/**",
                "lib/x86_64/**"
            )
            // JavaCV / OpenCV / openblas duplicate the same SO via "platform" pom;
            // dedupe so AGP doesn't fail packaging.
            pickFirsts += listOf("**/libopenblas.so", "**/libjnijavacpp.so")
        }
        resources {
            excludes += listOf(
                "META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/license.txt",
                "META-INF/NOTICE",  "META-INF/NOTICE.txt",  "META-INF/notice.txt",
                "META-INF/INDEX.LIST",
                "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA",
                "META-INF/AL2.0", "META-INF/LGPL2.1",
                "META-INF/native-image/**",
                "META-INF/versions/9/module-info.class"
            )
        }
    }

    buildTypes {
        release {
            // TODO: Add your own signing config for the release build.
            // Signing with the debug keys for now, so `flutter run --release` works.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    // Petzval renderer "thin" jar — our own classes only. Heavy transitive
    // deps (Javalin, graphql-java, JavaCV, etc.) pulled from Maven Central
    // below so Gradle can dedupe properly. The thin jar is produced by
    // `mvn package` in ../../java/petzval-renderer/ alongside the fat jar.
    implementation(files("libs/petzval-renderer.jar"))

    // Embedded HTTP + GraphQL surface (same versions as the Linux backend).
    implementation("io.javalin:javalin:6.3.0")
    implementation("com.graphql-java:graphql-java:22.3")
    implementation("com.graphql-java:graphql-java-extended-scalars:22.0")
    implementation("org.reactivestreams:reactive-streams:1.0.4")

    // JavaCV / OpenCV + opencv_contrib (dnn_superres, ximgproc), arm64-v8a only.
    implementation("org.bytedeco:javacv:1.5.10")
    implementation("org.bytedeco:opencv:4.9.0-1.5.10")
    implementation("org.bytedeco:opencv:4.9.0-1.5.10:android-arm64")
    implementation("org.bytedeco:javacpp:1.5.10")
    implementation("org.bytedeco:javacpp:1.5.10:android-arm64")
    implementation("org.bytedeco:openblas:0.3.26-1.5.10")
    implementation("org.bytedeco:openblas:0.3.26-1.5.10:android-arm64")

    // JSON + logging (shared with backend).
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.0")
    implementation("org.slf4j:slf4j-api:2.0.16")
    implementation("org.slf4j:slf4j-simple:2.0.16")

    // Android platform glue used from MainActivity.
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.activity:activity:1.9.0")
    implementation("androidx.multidex:multidex:2.0.1")

    // Required by isCoreLibraryDesugaringEnabled = true.
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
}

flutter {
    source = "../.."
}
