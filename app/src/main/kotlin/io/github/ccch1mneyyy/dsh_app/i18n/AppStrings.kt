package io.github.ccch1mneyyy.dsh_app.i18n

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import java.util.Locale

object AppStrings {
    const val APP_NAME = "Phone MCP"

    const val LANG_SYSTEM = "system"
    const val LANG_ZH_CN = "zh-CN"
    const val LANG_ZH_TW = "zh-TW"
    const val LANG_EN = "en"

    private const val PREFS = "phone_mcp_prefs"
    private const val KEY = "app_language"

    @Volatile private var cache: Pair<String, Context>? = null

    /** `"zh-CN"`, `"zh-TW"`, `"en"`, or `null` to follow the system. */
    fun language(ctx: Context): String? =
        when ((ctx.applicationContext ?: ctx).getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)) {
            "zh", LANG_ZH_CN -> LANG_ZH_CN
            LANG_ZH_TW -> LANG_ZH_TW
            LANG_EN -> LANG_EN
            else -> null
        }

    fun setLanguage(ctx: Context, lang: String?) {
        val normalized = when (lang) {
            "zh", LANG_ZH_CN -> LANG_ZH_CN
            LANG_ZH_TW -> LANG_ZH_TW
            LANG_EN -> LANG_EN
            else -> LANG_SYSTEM
        }
        (ctx.applicationContext ?: ctx)
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, normalized)
            .apply()
        cache = null
    }

    /** True when native text comes out in English. */
    fun isEnglish(ctx: Context): Boolean =
        context(ctx).resources.configuration.locales[0].language != "zh"

    fun wrapBaseContext(base: Context): Context {
        val lang = language(base) ?: return base
        val locale = when (lang) {
            LANG_ZH_CN -> Locale.SIMPLIFIED_CHINESE
            LANG_ZH_TW -> Locale.TRADITIONAL_CHINESE
            else -> Locale.ENGLISH
        }
        val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
        return base.createConfigurationContext(config)
    }

    /** A context whose resources are in the app language. */
    fun context(ctx: Context): Context {
        val lang = language(ctx) ?: return ctx
        val app = ctx.applicationContext ?: ctx
        cache?.let { (l, c) -> if (l == lang) return c }
        val locale = when (lang) {
            LANG_ZH_CN -> Locale.SIMPLIFIED_CHINESE
            LANG_ZH_TW -> Locale.TRADITIONAL_CHINESE
            else -> Locale.ENGLISH
        }
        val config = Configuration(app.resources.configuration).apply { setLocale(locale) }
        return app.createConfigurationContext(config).also { cache = lang to it }
    }

    fun get(ctx: Context, @StringRes id: Int): String = context(ctx).getString(id)

    fun get(ctx: Context, @StringRes id: Int, vararg args: Any): String = context(ctx).getString(id, *args)

    fun plural(ctx: Context, @PluralsRes id: Int, count: Int, vararg args: Any): String =
        context(ctx).resources.getQuantityString(id, count, *args)
}
