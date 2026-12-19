package com.hirorizuki.xianmusic.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Design tokens (skala figma-designer): semua spacing/radius di layar yang
 * sudah dimigrasi harus mengambil dari sini, bukan literal per komponen.
 */
object KuroSpacing {
    val none = 0.dp
    val xxs = 2.dp
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val xxxl = 40.dp
    val huge = 48.dp
    val giant = 64.dp
}

object KuroRadius {
    val none = 0.dp
    val xs = 2.dp
    val sm = 4.dp
    val md = 6.dp
    val lg = 6.dp
    val xl = 8.dp
    val xxl = 12.dp
    val xxxl = 16.dp
    val full = 999.dp
}
