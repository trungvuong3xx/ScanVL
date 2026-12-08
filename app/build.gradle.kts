plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Số build tăng dần trên GitHub Actions (fallback local = 11) -> cả APK local lẫn GitHub đều cài đè được lên v1.0.10
val ciBuildNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 11

// Khóa ký cố định trong dự án để đồng bộ 100% giữa máy tính và GitHub Actions
val releaseKeystoreFile = rootProject.file("keystore/scanvl-release.jks")

android {
    namespace = "com.scanvl.app"
    compileSdk = 34

    signingConfigs {
        create("release") {
            if (releaseKeystoreFile.exists()) {
                storeFile = releaseKeystoreFile
                storePassword = "S5reEGbWMsHL9aTXki28"
                keyAlias = "scanvl"
                keyPassword = "S5reEGbWMsHL9aTXki28"
            }
        }
    }

    defaultConfig {
        applicationId = "com.scanvl.app"
        minSdk = 24
        targetSdk = 34
        versionCode = ciBuildNumber
        versionName = "1.0.$ciBuildNumber"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O3")
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Bảo toàn file model neural nhị phân không bị nén lặp lãng phí & hỗ trợ mmap đọc tức thì
    androidResources {
        noCompress += listOf("bin")
    }

    buildTypes {
        release {
            // R8: thu gọn + tối ưu code -> APK nhẹ, chạy mượt hơn bản debug rất nhiều
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (releaseKeystoreFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        compose = true
        buildConfig = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.all {
            System.getProperty("scanvl.visualOut")?.let { v ->
                it.systemProperty("scanvl.visualOut", v)
            }
        }
    }
}

dependencies {
    // CameraX cho giao diện camera quét tùy biến (Cân bằng điện thoại, Chụp đơn, Chụp hàng loạt)
    val cameraXVersion = "1.4.0"
    implementation("androidx.camera:camera-core:$cameraXVersion")
    implementation("androidx.camera:camera-camera2:$cameraXVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraXVersion")
    implementation("androidx.camera:camera-view:$cameraXVersion")

    // Đọc EXIF orientation chuẩn khi xử lý ảnh chụp trên mọi dòng máy
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // AndroidX Core & Lifecycle
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Jetpack Compose BOM & Material 3
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    // Coil: thumbnail tự giải mã đúng kích thước hiển thị
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Kéo-thả sắp xếp trang trong lưới
    implementation("sh.calvin.reorderable:reorderable:2.4.0")

    // Kotlin Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")

    // OCR Offline tiếng Việt/Latin qua Google Play Services (unbundled: 0 file .so 4KB, giữ chuẩn 16KB & APK siêu nhẹ!)
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.1")

    // Cài sẵn Baseline Profile của Compose khi sideload APK -> mở app & cuộn mượt ngay lần đầu
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Unit test: kiểm chứng PDF hợp lệ + nhận diện tài liệu + tốc độ
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.apache.pdfbox:pdfbox:2.0.32")

    // Debugging Compose Tooling
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
