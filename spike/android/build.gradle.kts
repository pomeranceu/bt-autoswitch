plugins { id("com.android.application") version "9.5.0" }

android {
    namespace = "cz.btautoswitch.spike"
    compileSdk = 36
    defaultConfig {
        applicationId = "cz.btautoswitch.spike"
        minSdk = 26
        // throwaway spike: old target so hidden Bluetooth APIs are least restricted
        targetSdk = 28
        versionCode = 1
        versionName = "spike"
    }
}
