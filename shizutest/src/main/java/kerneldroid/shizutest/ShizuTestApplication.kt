package kerneldroid.shizutest

import android.app.Application
import android.content.Context
import kerneldroid.nightzuku.util.HiddenApiIntrospector

class ShizuTestApplication : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        HiddenApiIntrospector.exemptHiddenApis()
    }
}
