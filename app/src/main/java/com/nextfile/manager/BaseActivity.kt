package com.nextfile.manager

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import com.nextfile.manager.util.LocaleManager

/** Base activity that re-applies the app locale on recreation. */
open class BaseActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleManager.applyLocale(newBase))
    }
}
