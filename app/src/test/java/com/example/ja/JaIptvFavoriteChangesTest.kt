package com.example.ja

import org.junit.Assert.assertEquals
import org.junit.Test

class JaIptvFavoriteChangesTest {
    private fun change(favorite: Boolean, time: Long) = JaIptvFavoriteChanges.Change(favorite, time)

    @Test fun removalSurvivesOldCloudFavorites() {
        val changes = JaIptvFavoriteChanges.merge(mapOf("a" to change(false, 20)), emptyMap())
        assertEquals(setOf("b"), JaIptvFavoriteChanges.membership(setOf("a", "b"), changes))
    }

    @Test fun newerAdditionRestoresFavorite() {
        val changes = JaIptvFavoriteChanges.merge(mapOf("a" to change(true, 30)), mapOf("a" to change(false, 20)))
        assertEquals(setOf("a"), JaIptvFavoriteChanges.membership(emptySet(), changes))
    }

    @Test fun remoteRemovalAndTieAreStableInEitherDirection() {
        val add = mapOf("a" to change(true, 20))
        val remove = mapOf("a" to change(false, 20))
        assertEquals(remove, JaIptvFavoriteChanges.merge(add, remove))
        assertEquals(remove, JaIptvFavoriteChanges.merge(remove, add))
        assertEquals(remove, JaIptvFavoriteChanges.merge(emptyMap(), remove))
    }

    @Test fun legacyFavoritesArePreservedWithoutChanges() {
        assertEquals(setOf("a", "b"), JaIptvFavoriteChanges.membership(setOf("a", "b"), emptyMap()))
    }
}
