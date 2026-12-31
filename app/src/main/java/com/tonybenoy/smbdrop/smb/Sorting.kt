package com.tonybenoy.smbdrop.smb

/** Folder listing order. Folders always come first. */
enum class SortBy(val label: String, val startsDescending: Boolean) {
    NAME("Name", false), DATE("Date", true), SIZE("Size", true), TYPE("Type", false)
}

object Sorting {
    /** Case-insensitive, with runs of digits compared as numbers: "img2" comes before "img10". */
    fun natural(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            if (a[i] in '0'..'9' && b[j] in '0'..'9') {
                var x = i; while (x < a.length && a[x] in '0'..'9') x++
                var y = j; while (y < b.length && b[y] in '0'..'9') y++
                val m = a.substring(i, x).trimStart('0'); val n = b.substring(j, y).trimStart('0')
                val c = if (m.length != n.length) m.length - n.length else m.compareTo(n)
                if (c != 0) return c
                i = x; j = y
            } else {
                val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }

    private fun ext(e: RemoteEntry) = if (e.isDir) "" else e.name.substringAfterLast('.', "").lowercase()

    fun sort(entries: List<RemoteEntry>, by: SortBy, descending: Boolean): List<RemoteEntry> {
        val key = Comparator<RemoteEntry> { a, b ->
            when (by) {
                SortBy.NAME -> natural(a.name, b.name)
                SortBy.DATE -> a.modified.compareTo(b.modified)
                SortBy.SIZE -> a.size.compareTo(b.size)
                SortBy.TYPE -> ext(a).compareTo(ext(b))
            }
        }
        return entries.sortedWith(
            compareByDescending<RemoteEntry> { it.isDir }
                .then(if (descending) key.reversed() else key)
                .thenComparator { a, b -> natural(a.name, b.name) },   // equal keys stay readable
        )
    }
}
