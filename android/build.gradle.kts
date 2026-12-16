plugins { id("com.android.application") version "9.5.0" }

android {
    namespace = "cz.btautoswitch"
    compileSdk = 36
    defaultConfig {
        applicationId = "cz.btautoswitch"
        // CompanionDeviceManager.associate(…, Executor, …) and POST_NOTIFICATIONS
        minSdk = 33
        targetSdk = 36
        versionCode = 2
        versionName = "2"
    }
    signingConfigs {
        // CI signs with one fixed key (GitHub secret), so a new APK installs over the old one
        getByName("debug") {
            System.getenv("SIGNING_STORE")?.let {
                storeFile = file(it)
                storeType = "pkcs12"
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = "bt-autoswitch"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }
}

dependencies { testImplementation("junit:junit:4.13.2") }
