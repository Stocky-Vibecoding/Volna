package com.metrolist.android.utils

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import com.metrolist.android.R
import com.metrolist.shared.settings.Settings

private const val MANIFEST_PACKAGE = "com.metrolist.android"

enum class AppIcon(
    val aliasName: String,
    val title: String,
    val description: String,
    @DrawableRes val previewRes: Int,
    @DrawableRes val previewBackgroundRes: Int? = null,
    val enabledByDefault: Boolean = false,
) {
    ORIGINAL(
        aliasName = "MainActivityOriginal",
        title = "Волна (неон)",
        description = "Классическая неоновая V-волна Volna",
        previewRes = R.drawable.ic_launcher_volna_foreground,
        previewBackgroundRes = R.drawable.ic_launcher_volna_background,
        enabledByDefault = true,
    ),
    MASCOT(
        aliasName = "MainActivityMascot",
        title = "Маскот Volna",
        description = "Аниме-маскот в наушниках",
        previewRes = R.drawable.mascot_girl,
    ),
    VINYL(
        aliasName = "MainActivityVinyl",
        title = "Неон-винил",
        description = "Виниловая пластинка с неоновым ободом",
        previewRes = R.drawable.volna_cover_vinyl,
    ),
    CASSETTE(
        aliasName = "MainActivityCassette",
        title = "Ретро-кассета",
        description = "Synthwave-кассета со светящимися катушками",
        previewRes = R.drawable.volna_cover_cassette,
    ),
    SPECTRUM(
        aliasName = "MainActivitySpectrum",
        title = "Эквалайзер",
        description = "Неоновый аудиоспектр и импульс",
        previewRes = R.drawable.volna_cover_spectrum,
    ),
    MINIMAL(
        aliasName = "MainActivityMinimal",
        title = "Тёмный минимал",
        description = "Строгий тёмный значок со светлой нотой",
        previewRes = R.drawable.volna_cover_minimal,
    ),
    ;

    companion object {
        fun fromPreference(value: String): AppIcon =
            entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) } ?: ORIGINAL
    }
}

object IconUtils {
    @Synchronized
    fun syncWithPreference(context: Context) {
        val preferred = AppIcon.fromPreference(Settings.shared.appIcon)
        setIcon(context, preferred)
    }

    @Synchronized
    fun setIcon(
        context: Context,
        icon: AppIcon,
    ) {
        val pm = context.packageManager
        val selectedComponent = ComponentName(context, "$MANIFEST_PACKAGE.${icon.aliasName}")
        // Сначала включаем выбранный alias, чтобы иконка никогда не пропадала с рабочего стола
        if (pm.getComponentEnabledSetting(selectedComponent) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            pm.setComponentEnabledSetting(
                selectedComponent,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        AppIcon.entries.forEach { other ->
            if (other == icon) return@forEach
            val comp = ComponentName(context, "$MANIFEST_PACKAGE.${other.aliasName}")
            val state = pm.getComponentEnabledSetting(comp)
            if (state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                pm.setComponentEnabledSetting(
                    comp,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
