plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.notiforwarder"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.notiforwarderiiibnm"
        minSdk = 26
        targetSdk = 34
        versionCode = 7
        versionName = "7.77"

        // خواندن آدرس و توکن از دستورات Gradle (که توسط Actions تزریق می‌شود)
        buildConfigField("String", "WORKER_URL", "\"${project.findProperty("workerUrl") ?: ""}\"")
        buildConfigField("String", "SECRET_TOKEN", "\"${project.findProperty("secretToken") ?: ""}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    // برای ارسال HTTP نیازی به کتاب‌خانه‌ی اضافی نیست
}
