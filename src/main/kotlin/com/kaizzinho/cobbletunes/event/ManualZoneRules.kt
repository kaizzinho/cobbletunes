package com.kaizzinho.cobbletunes.event

internal object ManualZoneRules {
    const val MAX_BOX_OFFSET = 64
    const val ZONE_PREFIX = "cobbletunes_zone:"
    private const val RANGE_PREFIX = "cobbletunes_range:"
    private const val BOX_PREFIX = "cobbletunes_box:"
    private const val PRIORITY_PREFIX = "cobbletunes_priority:"
    private const val DEFAULT_RADIUS = 12
    private const val MAX_RADIUS = 32
    private const val MAX_PRIORITY = 1000

    data class BlockOffset(val x: Int, val y: Int, val z: Int)

    data class ZoneBox(val min: BlockOffset, val max: BlockOffset) {
        fun contains(offset: BlockOffset): Boolean =
            offset.x in min.x..max.x && offset.y in min.y..max.y && offset.z in min.z..max.z
    }

    data class Zone(val id: String, val radius: Int, val box: ZoneBox?, val priority: Int) {
        fun contains(offset: BlockOffset, distanceSquared: Double): Boolean =
            box?.contains(offset) ?: (distanceSquared <= radius.toDouble() * radius)
    }

    data class Candidate(val zone: Zone, val distanceSquared: Double)

    fun parse(tags: Set<String>): Zone? {
        val id = tags.asSequence()
            .filter { it.startsWith(ZONE_PREFIX) }
            .map { it.removePrefix(ZONE_PREFIX) }
            .filter { it.isNotBlank() }
            .sorted()
            .firstOrNull() ?: return null

        val radius = tags.asSequence()
            .filter { it.startsWith(RANGE_PREFIX) }
            .mapNotNull { it.removePrefix(RANGE_PREFIX).toIntOrNull() }
            .filter { it in 1..MAX_RADIUS }
            .minOrNull() ?: DEFAULT_RADIUS

        val boxes = tags.filter { it.startsWith(BOX_PREFIX) }
        // invalid box tags never become leaking spheres
        val box = if (boxes.isEmpty()) null else {
            if (boxes.size != 1) return null
            parseBox(boxes.single().removePrefix(BOX_PREFIX)) ?: return null
        }

        val priority = tags.asSequence()
            .filter { it.startsWith(PRIORITY_PREFIX) }
            .mapNotNull { it.removePrefix(PRIORITY_PREFIX).toIntOrNull() }
            .filter { it in -MAX_PRIORITY..MAX_PRIORITY }
            .minOrNull() ?: 0

        return Zone(id, radius, box, priority)
    }

    private fun parseBox(value: String): ZoneBox? {
        val parts = value.split(',')
        if (parts.size != 6) return null
        val offsets = parts.map { it.toIntOrNull() ?: return null }
        if (offsets.any { it !in -MAX_BOX_OFFSET..MAX_BOX_OFFSET }) return null
        val (x1, y1, z1) = offsets
        val x2 = offsets[3]
        val y2 = offsets[4]
        val z2 = offsets[5]
        if (x1 > x2 || y1 > y2 || z1 > z2) return null
        return ZoneBox(BlockOffset(x1, y1, z1), BlockOffset(x2, y2, z2))
    }

    fun shouldSendZone(previous: String?, current: String, sameSession: Boolean): Boolean =
        current != previous.orEmpty() || (!sameSession && current.isNotEmpty())

    fun select(candidates: Iterable<Candidate>): Zone? = candidates.minWithOrNull(
        compareByDescending<Candidate> { it.zone.priority }
            .thenBy { it.distanceSquared }
            .thenBy { it.zone.id }
    )?.zone
}
