package com.magno.chbridge

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

// --- Cohesive Neon-Arcade Dark Design Tokens ---
object ChColors {
    val Bg = Color(0xFF0A0D14)
    val Surface = Color(0xFF141926)
    val SurfaceHigh = Color(0xFF1C2333)
    val SurfacePress = Color(0xFF232C40)
    val Border = Color(0xFF263047)
    val BorderSoft = Color(0xFF1E2638)

    val Green = Color(0xFF22C55E)
    val GreenDark = Color(0xFF052010)
    val Cyan = Color(0xFF38BDF8)
    val CyanDark = Color(0xFF041724)
    val Purple = Color(0xFF8B5CF6)
    val PurpleBright = Color(0xFFA78BFA)
    val Amber = Color(0xFFF59E0B)
    val AmberDark = Color(0xFF1F1300)
    val Red = Color(0xFFEF4444)

    val Text = Color(0xFFF1F5F9)
    val Muted = Color(0xFF94A3B8)
    val Dim = Color(0xFF64748B)
}

enum class AppNavTab(val id: String, val label: String, val icon: ImageVector) {
    PLAY("play", "Play", Icons.Rounded.SportsEsports),
    STUDIO("studio", "Studio", Icons.Rounded.AutoAwesome),
    LIBRARY("library", "Library", Icons.Rounded.LibraryMusic),
}

// In-memory LRU cache for song cover thumbnails so Library scrolls smoothly at 120fps.
object CoverCache {
    private val cache = object : LruCache<String, Bitmap>(48) {}
    fun get(key: String): Bitmap? = cache.get(key)
    fun put(key: String, bmp: Bitmap) { cache.put(key, bmp) }
}

private val COVER_PALETTES = listOf(
    listOf(Color(0xFF6366F1), Color(0xFF0EA5E9)),
    listOf(Color(0xFF8B5CF6), Color(0xFFEC4899)),
    listOf(Color(0xFF10B981), Color(0xFF06B6D4)),
    listOf(Color(0xFFF59E0B), Color(0xFFEF4444)),
    listOf(Color(0xFF3B82F6), Color(0xFF22C55E)),
)

@Composable
fun SongCoverThumbnail(
    api: SunoApi,
    base: String,
    song: SunoSongRow,
    size: Dp = 52.dp,
    cornerRadius: Dp = 12.dp,
) {
    val cacheKey = "$base|${song.folder}"
    var bmp by remember(cacheKey) { mutableStateOf(CoverCache.get(cacheKey)) }
    LaunchedEffect(cacheKey, song.hasCover) {
        if (bmp == null && song.hasCover) {
            val loaded = runCatching { api.fetchCoverBitmap(base, song.folder) }.getOrNull()
            if (loaded != null) {
                CoverCache.put(cacheKey, loaded)
                bmp = loaded
            }
        }
    }
    val palette = COVER_PALETTES[abs(song.folder.hashCode()) % COVER_PALETTES.size]
    if (bmp != null) {
        Image(
            bitmap = bmp!!.asImageBitmap(),
            contentDescription = song.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(RoundedCornerShape(cornerRadius)),
        )
    } else {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(cornerRadius))
                .background(Brush.linearGradient(palette)),
        ) {
            Icon(
                imageVector = Icons.Rounded.MusicNote,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(size * 0.48f),
            )
        }
    }
}

@Composable
fun GlowingIconTile(
    icon: ImageVector,
    accent: Color,
    size: Dp = 36.dp,
    iconSize: Dp = 20.dp,
    cornerRadius: Dp = 10.dp,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius))
            .background(accent.copy(alpha = 0.16f)),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
fun StatusDotPill(
    text: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.40f)),
        shape = RoundedCornerShape(999.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(accent))
            Text(
                text = text,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = accent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun TelemetryTile(
    icon: ImageVector,
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Surface(
        color = ChColors.SurfaceHigh.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, ChColors.BorderSoft),
        shape = RoundedCornerShape(14.dp),
        modifier = if (onClick != null) modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick) else modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlowingIconTile(icon = icon, accent = accent, size = 34.dp, iconSize = 18.dp, cornerRadius = 10.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    text = label,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ChColors.Muted,
                    maxLines = 1,
                )
                Text(
                    text = value,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = ChColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun HeroGradientButton(
    icon: ImageVector,
    text: String,
    colors: List<Color>,
    contentColor: Color,
    enabled: Boolean = true,
    height: Dp = 56.dp,
    onClick: () -> Unit,
) {
    val bgBrush = if (enabled) {
        Brush.horizontalGradient(colors)
    } else {
        Brush.horizontalGradient(listOf(ChColors.SurfaceHigh, ChColors.SurfaceHigh))
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(16.dp))
            .background(bgBrush)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) contentColor else ChColors.Dim,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = text,
                fontSize = 16.sp,
                fontWeight = FontWeight.ExtraBold,
                color = if (enabled) contentColor else ChColors.Dim,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun IconChipButton(
    icon: ImageVector,
    text: String,
    containerColor: Color,
    contentColor: Color,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    onClick: () -> Unit,
) {
    Surface(
        color = if (enabled) containerColor else ChColors.SurfaceHigh,
        border = borderColor?.let { BorderStroke(1.dp, it) },
        shape = RoundedCornerShape(13.dp),
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(46.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) contentColor else ChColors.Dim,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = text,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = if (enabled) contentColor else ChColors.Dim,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun ChBottomNavBar(
    current: AppNavTab,
    onSelect: (AppNavTab) -> Unit,
    libraryCount: Int? = null,
) {
    Surface(
        color = Color(0xFF0E131E),
        border = BorderStroke(1.dp, ChColors.Border),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppNavTab.entries.forEach { tab ->
                val selected = current == tab
                val accent = when (tab) {
                    AppNavTab.PLAY -> ChColors.Green
                    AppNavTab.STUDIO -> ChColors.PurpleBright
                    AppNavTab.LIBRARY -> ChColors.Cyan
                }
                Surface(
                    color = if (selected) accent.copy(alpha = 0.16f) else Color.Transparent,
                    border = if (selected) BorderStroke(1.dp, accent.copy(alpha = 0.45f)) else null,
                    shape = RoundedCornerShape(14.dp),
                    onClick = { onSelect(tab) },
                    modifier = Modifier.weight(1f).height(52.dp),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(contentAlignment = Alignment.TopEnd) {
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = tab.label,
                                tint = if (selected) accent else ChColors.Muted,
                                modifier = Modifier.size(22.dp),
                            )
                            if (tab == AppNavTab.LIBRARY && libraryCount != null && libraryCount > 0) {
                                Surface(
                                    color = ChColors.Cyan,
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.offset(x = 12.dp, y = (-4).dp),
                                ) {
                                    Text(
                                        text = if (libraryCount > 99) "99+" else "$libraryCount",
                                        fontSize = 8.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = ChColors.CyanDark,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = tab.label,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) accent else ChColors.Muted,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SectionHeaderRow(
    icon: ImageVector,
    title: String,
    accent: Color = ChColors.Muted,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
            Text(
                text = title.uppercase(),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.9.sp,
                color = ChColors.Muted,
            )
        }
        trailing?.invoke()
    }
}
