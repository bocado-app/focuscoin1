package com.focuscoin.app

import java.util.Locale

internal fun formatCoinCents(cents: Int): String = formatCoinValue(cents / 100.0)

internal fun formatCoinValue(coins: Double): String {
    val formatted = String.format(Locale.US, "%.2f", coins.coerceAtLeast(0.0))
    return formatted.trimEnd('0').trimEnd('.')
}
