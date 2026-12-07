package healthcheck

/** Split at missing buckets so the line and the min/max band never bridge a gap. */
fun heartSegments(points: List<HeartBucket>): List<List<HeartBucket>> {
    val result = mutableListOf<List<HeartBucket>>()
    var current = mutableListOf<HeartBucket>()
    for (point in points) {
        if (point.value == null) {
            if (current.isNotEmpty()) result.add(current)
            current = mutableListOf()
        } else current.add(point)
    }
    if (current.isNotEmpty()) result.add(current)
    return result
}
