plugins { id("com.android.application") version "9.5.0" }

android {
    namespace = "cz.btautoswitch.spike"
    compileSdk = 36
    defaultConfig {
        applicationId = "cz.btautoswitch.spike"
        minSdk = 26
        // target 28 hid the BLUETOOTH_CONNECT prompt on Android 17, so the app saw no devices
        targetSdk = 36
        versionCode = 4
        versionName = "spike-4"
    }
}
