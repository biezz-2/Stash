package com.stash.data.spotify

/**
 * Builds and validates the library URIs [SpotifyLibrary.addToLibrary]
 * accepts. Bare ids and full URIs are both accepted; anything else
 * (URLs, other entity types, blank) is rejected so a malformed id can
 * never reach the mutation as a silently-wrong save.
 */
object SpotifyLibraryUris {
    private val ID = Regex("[A-Za-z0-9]{22}")

    fun track(idOrUri: String): String? = uri("track", idOrUri)
    fun album(idOrUri: String): String? = uri("album", idOrUri)
    fun artist(idOrUri: String): String? = uri("artist", idOrUri)

    private fun uri(type: String, idOrUri: String): String? {
        val trimmed = idOrUri.trim()
        val id = when {
            trimmed.startsWith("spotify:$type:") -> trimmed.removePrefix("spotify:$type:")
            trimmed.startsWith("spotify:") -> return null
            else -> trimmed
        }
        return if (ID.matches(id)) "spotify:$type:$id" else null
    }
}
