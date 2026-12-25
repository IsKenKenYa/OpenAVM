package org.openavm.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/**
 * 遵循 Google Material 3 Expressive (MD3E / Material3 1.5.0) 规范的应用主题：
 * - 宿主 minSdk 34，原生启用系统动态色彩（Dynamic Color）自动跟随壁纸与深浅色模式；
 * - 启用物理弹簧驱动的 `MotionScheme.expressive()` 动效与 Expressive 形状、排版体系。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OpenAvmTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = if (darkTheme) {
        dynamicDarkColorScheme(context)
    } else {
        dynamicLightColorScheme(context)
    }

    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
