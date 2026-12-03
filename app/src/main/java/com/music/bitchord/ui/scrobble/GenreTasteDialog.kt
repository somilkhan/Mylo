package com.music.bitchord.ui.scrobble

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.music.bitchord.R
import com.music.bitchord.data.scrobbling.LastFM
import com.music.bitchord.data.scrobbling.LastFmStatsPeriod
import com.music.bitchord.data.stats.ArtistFacts
import com.music.bitchord.ui.scrobble.stats.rememberCountFormat
import com.music.bitchord.ui.scrobble.stats.toQuantity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

internal data class GenreTasteEntry(val genre: String, val artistPlays: Long)

/** The artist ranking and play weights come only from Last.fm; tags are Last.fm artist tags. */
internal fun rankLastFmGenreTaste(
    artists: List<LastFM.RankedArtist>,
    tagsForArtist: (String) -> List<String>,
): List<GenreTasteEntry> {
    val totals = linkedMapOf<String, Long>()
    artists.forEach { artist ->
        tagsForArtist(artist.name).distinct().forEach { genre ->
            totals[genre] = (totals[genre] ?: 0L) + artist.playCount.coerceAtLeast(0L)
        }
    }
    return totals.entries
        .filter { it.value > 0L }
        .map { GenreTasteEntry(it.key, it.value) }
        .sortedWith(compareByDescending<GenreTasteEntry> { it.artistPlays }.thenBy { it.genre.lowercase() })
}

@Composable
internal fun GenreTasteDialog(
    artists: List<LastFM.RankedArtist>,
    period: LastFmStatsPeriod,
    revision: Int,
    onDismiss: () -> Unit,
) {
    val rows = remember(artists, revision) {
        rankLastFmGenreTaste(artists) { ArtistFacts.genresFor(it) }
    }
    val numberFormat = rememberCountFormat()
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(24.dp)) {
                Text(
                    text = stringResource(R.string.scrobble_stats_genres_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.scrobble_stats_genres_source,
                        stringResource(period.shortLabel),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                if (rows.isEmpty()) {
                    Text(
                        text = stringResource(R.string.scrobble_stats_genres_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 18.dp),
                    )
                } else {
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(rows, key = { it.genre }) { row ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 11.dp),
                                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
                            ) {
                                Text(row.genre, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                Spacer(Modifier.width(16.dp))
                                Text(
                                    text = "${numberFormat.format(row.artistPlays)} ${pluralStringResource(R.plurals.scrobble_stats_plays_unit, row.artistPlays.toQuantity())}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.close))
                }
            }
        }
    }
}
