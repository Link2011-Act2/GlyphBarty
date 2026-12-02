package jp.linkserver.glyphvisualizer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import jp.linkserver.glyphvisualizer.BuildConfig
import jp.linkserver.glyphvisualizer.R
import jp.linkserver.glyphvisualizer.TrickuildMetadata

@Composable
internal fun VersionDetailsDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    versionName: String = BuildConfig.VERSION_NAME,
    versionCode: Int = BuildConfig.VERSION_CODE,
    buildNumber: String = TrickuildMetadata.BUILD_NUMBER,
    codename: String = TrickuildMetadata.CODE_NAME,
    personalityNumber: Int = TrickuildMetadata.PERSONALITY_NUMBER,
) {
    val personality = VersionPersonality.fromNumber(personalityNumber)
    AlertDialog(
        modifier = modifier.testTag("version_details_dialog"),
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.about_version_details_title), fontFamily = FontFamily.SansSerif) },
        text = {
            SelectionContainer {
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("version_details_content"),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DetailLabel(stringResource(R.string.about_version_details_version))
                        Text(versionName, Modifier.fillMaxWidth().testTag("version_details_version"),
                            style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DetailLabel(stringResource(R.string.about_version_details_codename))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                codename, Modifier.alignByBaseline().testTag("version_details_codename"),
                                style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                stringResource(personality.nameResource), Modifier.alignByBaseline().testTag("version_details_personality"),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    DetailField(stringResource(R.string.about_version_details_internal_code), versionCode.toString(), "version_details_code")
                    DetailField(stringResource(R.string.about_version_details_build_number), buildNumber, "version_details_build")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(android.R.string.ok)) }
        },
    )
}

@Composable
private fun DetailLabel(label: String) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun DetailField(label: String, value: String, tag: String) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DetailLabel(label)
        Text(value, Modifier.fillMaxWidth().testTag(tag), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface)
    }
}
