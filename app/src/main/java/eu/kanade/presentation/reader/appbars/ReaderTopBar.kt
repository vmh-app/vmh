package eu.kanade.presentation.reader.appbars

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowBack
import mihon.icons.materialsymbols.rounded.Bookmark
import mihon.icons.materialsymbols.rounded.MoreVert
import mihon.icons.materialsymbols.roundedfilled.Bookmark
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

@Composable
fun ReaderTopBar(
    mangaTitle: String?,
    chapterTitle: String?,
    navigateUp: () -> Unit,
    bookmarked: Boolean,
    onToggleBookmarked: () -> Unit,
    onOpenInWebView: (() -> Unit)?,
    onOpenInBrowser: (() -> Unit)?,
    onShare: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val palette = rememberVmhLectorPalette()
    val hasChapterTitle = !chapterTitle.isNullOrBlank()
    var menuExpanded by remember { mutableStateOf(false) }

    val overflowActions = buildList {
        onOpenInWebView?.let {
            add(
                ReaderOverflowAction(
                    title = stringResource(MR.strings.action_open_in_web_view),
                    onClick = it,
                ),
            )
        }
        onOpenInBrowser?.let {
            add(
                ReaderOverflowAction(
                    title = stringResource(MR.strings.action_open_in_browser),
                    onClick = it,
                ),
            )
        }
        onShare?.let {
            add(
                ReaderOverflowAction(
                    title = stringResource(MR.strings.action_share),
                    onClick = it,
                ),
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.superficie)
            .drawBehind {
                drawRect(
                    color = palette.acento,
                    size = Size(width = 4.dp.toPx(), height = size.height),
                )
            }
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (hasChapterTitle) 68.dp else 56.dp)
                .padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = navigateUp,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = MaterialSymbols.AutoMirroredRounded.ArrowBack,
                    contentDescription = stringResource(MR.strings.action_bar_up_description),
                    modifier = Modifier.size(24.dp),
                    tint = palette.texto,
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp, end = 8.dp),
            ) {
                if (hasChapterTitle && mangaTitle != null) {
                    Text(
                        text = mangaTitle.uppercase(Locale.getDefault()),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.acento,
                        letterSpacing = 1.8.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 1.dp),
                    )
                }
                Text(
                    text = chapterTitle?.takeIf { it.isNotBlank() } ?: mangaTitle.orEmpty(),
                    style = MaterialTheme.typography.titleMedium,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.texto,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.basicMarquee(),
                )
            }

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (bookmarked) palette.coralActivo else Color.Transparent)
                    .border(1.dp, if (bookmarked) palette.coralActivo else palette.borde, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                IconButton(
                    onClick = onToggleBookmarked,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = if (bookmarked) {
                            MaterialSymbols.RoundedFilled.Bookmark
                        } else {
                            MaterialSymbols.Rounded.Bookmark
                        },
                        contentDescription = stringResource(
                            if (bookmarked) MR.strings.action_remove_bookmark else MR.strings.action_bookmark,
                        ),
                        modifier = Modifier.size(22.dp),
                        tint = if (bookmarked) palette.iconoActivo else palette.acento,
                    )
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = MaterialSymbols.Rounded.MoreVert,
                        contentDescription = "Menú",
                        modifier = Modifier.size(22.dp),
                        tint = palette.texto,
                    )
                }

                ReaderOverflowMenu(
                    actions = overflowActions,
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                )
            }
        }
    }
}
