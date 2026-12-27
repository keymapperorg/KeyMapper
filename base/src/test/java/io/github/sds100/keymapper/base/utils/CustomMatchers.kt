package io.github.sds100.keymapper.base.utils

import org.hamcrest.Matcher
import org.hamcrest.Matchers.equalTo

/**
 * Matches a map that contains exactly these entries and nothing else.
 */
fun <K, V> containsEntries(vararg entries: Pair<K, V>): Matcher<Map<out K, out V>> {
    return equalTo(mapOf(*entries))
}
