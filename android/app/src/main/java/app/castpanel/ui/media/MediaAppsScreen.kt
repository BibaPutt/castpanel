package app.castpanel.ui.media

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.castpanel.ui.media.data.MediaRepository
import app.castpanel.ui.media.data.SourcesCatalog

/**
 * "Apps & sources": searchable, offline list of every streaming / anime /
 * IPTV / media app and WatchWave embed provider merged into
 * `assets/media/sources_apps.json`. Rows only link out (repo / download);
 * CastPanel installs and bundles nothing from this list.
 */
@Composable
fun MediaAppsScreen(
    repo: MediaRepository,
    modifier: Modifier = Modifier,
) {
    var allApps by remember { mutableStateOf<List<SourceApp>?>(null) }
    var query by remember { mutableStateOf("") }
    var group by remember { mutableStateOf(SourcesCatalog.GROUP_ALL) }
    var selectedId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { allApps = repo.apps() }

    val apps = allApps
    val groupCounts = remember(apps) { apps.orEmpty().groupingBy { it.group }.eachCount() }
    val filtered = remember(apps, query, group) {
        if (apps == null) emptyList() else SourcesCatalog.search(apps, query, group)
    }
    val selected = remember(apps, selectedId) { apps?.firstOrNull { it.id == selectedId } }

    Column(modifier = modifier.fillMaxSize().background(WwBg)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp)
                .height(44.dp)
                .clip(RoundedCornerShape(50))
                .background(WwChipBg)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = WwMuted,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = TextStyle(color = WwText, fontSize = 14.sp),
                cursorBrush = SolidColor(WwAccent),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = "Search apps, providers, repos…",
                                color = WwMuted,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            if (query.isNotEmpty()) {
                WwIconButton(
                    icon = Icons.Filled.Close,
                    contentDescription = "Clear search",
                    size = 26.dp,
                    background = Color.Transparent,
                    onClick = { query = "" },
                )
            }
        }

        LazyRow(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(SourcesCatalog.GROUPS, key = { it.first }) { (key, label) ->
                val count = if (key == SourcesCatalog.GROUP_ALL) apps?.size ?: 0 else groupCounts[key] ?: 0
                WwChip(
                    text = if (count > 0) "$label ${fmtCount(count)}" else label,
                    selected = key == group,
                    onClick = { group = key },
                )
            }
        }

        val summary = when {
            apps == null -> "Loading apps…"
            query.isBlank() && group == SourcesCatalog.GROUP_ALL ->
                "${fmtCount(apps.size)} apps & providers · works offline"
            query.isBlank() ->
                "${fmtCount(filtered.size)} of ${fmtCount(apps.size)} · ${SourcesCatalog.groupLabel(group)}"
            else ->
                "${fmtCount(filtered.size)} of ${fmtCount(apps.size)} match \"${query.trim()}\""
        }
        Text(
            text = summary,
            color = WwMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
        )
        Text(
            text = "Apps are only shells: streams come from third-party add-ons. " +
                "WatchWave rows are embed link templates — nothing is bundled or installed by CastPanel.",
            color = WwMuted.copy(alpha = 0.8f),
            fontSize = 10.sp,
            lineHeight = 14.sp,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )

        if (apps == null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 26.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = WwAccent)
                Spacer(Modifier.width(10.dp))
                Text("Loading apps…", color = WwMuted, fontSize = 12.sp)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp),
            ) {
                if (filtered.isEmpty()) {
                    item(key = "empty") {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 30.dp)) {
                            Text(
                                text = "No apps match.",
                                color = WwText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = "Try fewer words, or pick the All chip.",
                                color = WwMuted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                } else {
                    items(filtered, key = { it.id }) { app ->
                        AppRow(app = app, onClick = { selectedId = app.id })
                    }
                }
            }
        }
    }

    selected?.let { app ->
        AppDetailDialog(app = app, onDismiss = { selectedId = null })
    }
}

@Composable
private fun AppRow(app: SourceApp, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(app = app, size = 48.dp)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.name,
                color = WwText,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = appMetaLine(app),
                color = if (app.isProvider) WwAccent else WwMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (app.description.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    text = app.description,
                    color = WwMuted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun AppIcon(app: SourceApp, size: Dp, corner: Dp = 10.dp) {
    val shape = RoundedCornerShape(corner)
    if (app.icon.startsWith("http://") || app.icon.startsWith("https://")) {
        RemoteImage(url = app.icon, modifier = Modifier.size(size).clip(shape))
    } else {
        Box(
            modifier = Modifier.size(size).clip(shape).background(WwChipBg),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initialsOf(app.name),
                color = WwMuted,
                fontSize = (size.value * 0.36f).sp,
                fontWeight = FontWeight.Black,
            )
        }
    }
}

/** "WatchWave · Web embed" / "Streaming · Android · ★ 21.4k". */
private fun appMetaLine(app: SourceApp): String {
    val parts = ArrayList<String>(3)
    parts.add(SourcesCatalog.groupLabel(app.group))
    if (app.platform.isNotBlank()) parts.add(app.platform)
    if (app.stars > 0) parts.add("★ ${fmtCount(app.stars)}")
    return parts.joinToString("  ·  ")
}

private fun fmtCount(n: Int): String = "%,d".format(n)

@Composable
private fun AppDetailDialog(app: SourceApp, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    fun open(url: String) {
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(WwCard)
                .border(1.dp, WwBorder, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app = app, size = 56.dp, corner = 12.dp)
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = app.name,
                        color = WwText,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = appMetaLine(app),
                        color = if (app.isProvider) WwAccent else WwMuted,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "From ${SourcesCatalog.originLabel(app.origin)}",
                        color = WwMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
            }

            if (app.description.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = app.description,
                    color = WwText.copy(alpha = 0.92f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }

            val facts = ArrayList<Pair<String, String>>(5)
            if (app.category.isNotBlank()) facts.add("Category" to app.category)
            if (app.stack.isNotBlank()) facts.add("Built with" to app.stack)
            if (app.license.isNotBlank()) facts.add("License" to app.license)
            if (app.packageName.isNotBlank()) facts.add("Package" to app.packageName)
            if (app.kinds.isNotEmpty()) {
                facts.add("Serves" to app.kinds.joinToString(", ") { k -> k.replaceFirstChar { it.uppercase() } })
            }
            if (facts.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                for ((label, value) in facts) {
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        Text(label, color = WwMuted, fontSize = 11.sp, modifier = Modifier.width(78.dp))
                        Text(value, color = WwText, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    }
                }
            }

            if (app.templates.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Embed link templates",
                    color = WwText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
                for ((kind, template) in app.templates) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = kind.replaceFirstChar { it.uppercase() },
                        color = WwMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = template,
                        color = WwMuted,
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            if (app.hasLinks) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (app.hasRepo) {
                        WwButton(
                            text = "Open repo",
                            icon = Icons.AutoMirrored.Filled.OpenInNew,
                            filled = true,
                            modifier = Modifier.weight(1f),
                            onClick = { open(app.repo) },
                        )
                    }
                    if (app.hasDownload) {
                        WwButton(
                            text = "Download",
                            icon = Icons.Filled.Download,
                            filled = !app.hasRepo,
                            modifier = Modifier.weight(1f),
                            onClick = { open(app.download) },
                        )
                    }
                }
            } else {
                Text(
                    text = "No repo or download link for this entry.",
                    color = WwMuted,
                    fontSize = 11.sp,
                )
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = if (app.isProvider) {
                    "Link template only: CastPanel does not host or bundle streams. " +
                        "Playback opens the embed URL as-is in the player."
                } else {
                    "Shell only: CastPanel does not bundle streams. Content comes from " +
                        "third-party extensions or add-ons — check your local laws."
                },
                color = WwMuted,
                fontSize = 10.sp,
                lineHeight = 14.sp,
            )

            Spacer(Modifier.height(12.dp))
            WwButton(
                text = "Close",
                filled = false,
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismiss,
            )
        }
    }
}
