package org.oms.signer.ui

/** Long-press delay used by both wallet workbench views before a drag can begin. */
internal const val WALLET_REORDER_LONG_PRESS_MILLIS = 280L

/**
 * Returns the target insertion slot for a dragged item using the original item centers.
 * Slot changes happen after crossing the midpoint to the adjacent item, including for rows
 * whose heights differ because of wrapping or larger system text.
 */
internal fun walletReorderTargetIndex(
    centers: List<Float>,
    originIndex: Int,
    deltaY: Float,
): Int {
    if (centers.isEmpty()) return 0
    val origin = originIndex.coerceIn(0, centers.lastIndex)
    if (!deltaY.isFinite()) return origin

    val draggedCenter = centers[origin] + deltaY
    var target = origin
    while (target < centers.lastIndex && draggedCenter >= (centers[target] + centers[target + 1]) / 2f) {
        target++
    }
    while (target > 0 && draggedCenter <= (centers[target - 1] + centers[target]) / 2f) {
        target--
    }
    return target
}

/** Moves one item to an insertion slot while preserving the order of every other item. */
internal fun <T> moveWalletItem(items: List<T>, fromIndex: Int, toIndex: Int): List<T> {
    if (items.isEmpty() || fromIndex !in items.indices) return items
    val target = toIndex.coerceIn(0, items.lastIndex)
    if (target == fromIndex) return items
    val reordered = items.toMutableList()
    val item = reordered.removeAt(fromIndex)
    reordered.add(target, item)
    return reordered
}
