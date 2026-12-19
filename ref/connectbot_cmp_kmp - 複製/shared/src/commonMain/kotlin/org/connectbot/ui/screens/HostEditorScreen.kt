package org.connectbot.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.connectbot.*
import org.connectbot.data.entity.ColorScheme
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.Profile
import org.connectbot.data.entity.Pubkey
import org.connectbot.ui.common.getIconColors
import org.connectbot.ui.common.getLocalizedColorSchemeDescription
import org.connectbot.ui.common.getLocalizedFontDisplayName
import org.connectbot.ui.screens.hosteditor.HostEditorViewModel
import org.connectbot.ui.screens.hosteditor.HostEditorUiState
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostEditorScreen(
    viewModel: HostEditorViewModel,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsState()

    HostEditorScreenContent(
        hostId = uiState.hostId,
        uiState = uiState,
        onNavigateBack = onNavigateBack,
        onQuickConnectChange = viewModel::updateQuickConnect,
        onNicknameChange = { nickname, isExpanded -> viewModel.updateNickname(nickname, isExpanded) },
        onProtocolChange = viewModel::updateProtocol,
        onUsernameChange = viewModel::updateUsername,
        onHostnameChange = viewModel::updateHostname,
        onPortChange = viewModel::updatePort,
        onColorChange = viewModel::updateColor,
        onPubkeyChange = viewModel::updatePubkeyId,
        onProfileChange = viewModel::updateProfileId,
        onUseAuthAgentChange = viewModel::updateUseAuthAgent,
        onCompressionChange = viewModel::updateCompression,
        onWantSessionChange = viewModel::updateWantSession,
        onStayConnectedChange = viewModel::updateStayConnected,
        onQuickDisconnectChange = viewModel::updateQuickDisconnect,
        onPostLoginChange = viewModel::updatePostLogin,
        onJumpHostChange = viewModel::updateJumpHostId,
        onIpVersionChange = viewModel::updateIpVersion,
        onPasswordChange = viewModel::updatePassword,
        onClearPassword = viewModel::clearSavedPassword,
        onSaveHost = { expandedMode -> viewModel.saveHost(expandedMode) },
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostEditorScreenContent(
    hostId: Long,
    uiState: HostEditorUiState,
    onNavigateBack: () -> Unit,
    onQuickConnectChange: (String) -> Unit,
    onNicknameChange: (String, Boolean) -> Unit,
    onProtocolChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onHostnameChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onColorChange: (String) -> Unit,
    onPubkeyChange: (Long) -> Unit,
    onProfileChange: (Long?) -> Unit,
    onUseAuthAgentChange: (String) -> Unit,
    onCompressionChange: (Boolean) -> Unit,
    onWantSessionChange: (Boolean) -> Unit,
    onStayConnectedChange: (Boolean) -> Unit,
    onQuickDisconnectChange: (Boolean) -> Unit,
    onPostLoginChange: (String) -> Unit,
    onJumpHostChange: (Long?) -> Unit,
    onIpVersionChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onClearPassword: () -> Unit,
    onSaveHost: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showProtocolMenu by remember { mutableStateOf(false) }
    var expandedMode by remember(uiState.isLoading) {
        mutableStateOf(hostId != -1L && !uiState.isNicknameMatching)
    }
    val protocols = listOf("ssh", "telnet", "local")

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (hostId == -1L) {
                            stringResource(Res.string.hostpref_add_host)
                        } else {
                            stringResource(Res.string.hostpref_setting_title)
                        },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(Res.string.button_navigate_up),
                        )
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            onSaveHost(expandedMode)
                            onNavigateBack()
                        },
                        enabled = if (expandedMode) {
                            uiState.protocol == "local" || uiState.hostname.isNotBlank()
                        } else {
                            uiState.quickConnect.isNotBlank()
                        },
                    ) {
                        Text(stringResource(if (hostId == -1L) Res.string.hostpref_add_host else Res.string.hostpref_save_host))
                    }
                },
            )
        },
        modifier = modifier,
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
                .imePadding(),
        ) {
            if (!expandedMode) {
                OutlinedTextField(
                    value = uiState.quickConnect,
                    onValueChange = onQuickConnectChange,
                    label = { Text(stringResource(Res.string.host_editor_quick_connect_label)) },
                    placeholder = { Text(stringResource(Res.string.host_editor_quick_connect_placeholder)) },
                    supportingText = { Text(stringResource(Res.string.host_editor_quick_connect_example)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { expandedMode = true }
                        .padding(vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.host_editor_show_advanced),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Default.ExpandMore,
                        contentDescription = stringResource(Res.string.expand),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                OutlinedTextField(
                    value = uiState.nickname,
                    onValueChange = { onNicknameChange(it, expandedMode) },
                    label = { Text(stringResource(Res.string.hostpref_nickname_title)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                val isCollapseEnabled = uiState.isNicknameMatching
                val collapseColor = if (isCollapseEnabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = isCollapseEnabled) { expandedMode = false }
                        .padding(vertical = 8.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.host_editor_hide_advanced),
                        style = MaterialTheme.typography.bodyMedium,
                        color = collapseColor,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Default.ExpandLess,
                        contentDescription = stringResource(Res.string.button_collapse),
                        tint = collapseColor,
                    )
                }
            }

            if (expandedMode) {
                ExposedDropdownMenuBox(
                    expanded = showProtocolMenu,
                    onExpandedChange = { showProtocolMenu = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                ) {
                    OutlinedTextField(
                        value = uiState.protocol,
                        onValueChange = {},
                        label = { Text(stringResource(Res.string.protocol_spinner_label)) },
                        readOnly = true,
                        singleLine = true,
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = showProtocolMenu)
                        },
                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth(),
                    )

                    ExposedDropdownMenu(
                        expanded = showProtocolMenu,
                        onDismissRequest = { showProtocolMenu = false },
                    ) {
                        protocols.forEach { protocol ->
                            DropdownMenuItem(
                                text = { Text(protocol) },
                                onClick = {
                                    onProtocolChange(protocol)
                                    showProtocolMenu = false
                                },
                                contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                            )
                        }
                    }
                }

                if (uiState.protocol != "local") {
                    OutlinedTextField(
                        value = uiState.username,
                        onValueChange = onUsernameChange,
                        label = { Text(stringResource(Res.string.hostpref_username_title)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        singleLine = true,
                    )

                    OutlinedTextField(
                        value = uiState.hostname,
                        onValueChange = onHostnameChange,
                        label = { Text(stringResource(Res.string.hostpref_hostname_title)) },
                        isError = uiState.hostname.isBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        singleLine = true,
                    )

                    OutlinedTextField(
                        value = uiState.port,
                        onValueChange = onPortChange,
                        label = { Text(stringResource(Res.string.hostpref_port_title)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        singleLine = true,
                    )

                    IpVersionSelector(
                        ipVersion = uiState.ipVersion,
                        onIpVersionSelect = onIpVersionChange,
                        modifier = Modifier.padding(top = 8.dp),
                    )

                    if (uiState.protocol == "ssh") {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
                        OutlinedTextField(
                            value = uiState.password,
                            onValueChange = onPasswordChange,
                            label = {
                                Text(
                                    if (uiState.hasExistingPassword && uiState.password.isEmpty()) {
                                        stringResource(Res.string.hostpref_password_unchanged)
                                    } else {
                                        stringResource(Res.string.hostpref_password_title)
                                    },
                                )
                            },
                            supportingText = {
                                Text(stringResource(Res.string.hostpref_save_password_summary))
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )

                        if (uiState.hasExistingPassword) {
                            TextButton(
                                onClick = onClearPassword,
                                modifier = Modifier.padding(top = 4.dp),
                            ) {
                                Text(stringResource(Res.string.hostpref_clear_password))
                            }
                        }
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            ColorSelector(
                selectedColor = uiState.color,
                onColorSelect = onColorChange,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            PubkeySelector(
                pubkeyId = uiState.pubkeyId,
                availablePubkeys = uiState.availablePubkeys,
                onPubkeySelect = onPubkeyChange,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            ProfileSelector(
                profileId = uiState.profileId,
                availableProfiles = uiState.availableProfiles,
                onProfileSelect = onProfileChange,
            )

            if (uiState.protocol == "ssh") {
                HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
                JumpHostSelector(
                    jumpHostId = uiState.jumpHostId,
                    availableJumpHosts = uiState.availableJumpHosts,
                    onJumpHostSelect = onJumpHostChange,
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SwitchPreference(
                title = stringResource(Res.string.hostpref_authagent_title),
                checked = uiState.useAuthAgent != "no",
                onCheckedChange = { checked ->
                    onUseAuthAgentChange(if (checked) "yes" else "no")
                },
            )

            if (uiState.useAuthAgent != "no") {
                SwitchPreference(
                    title = stringResource(Res.string.hostpref_authagent_with_confirmation),
                    checked = uiState.useAuthAgent == "confirm",
                    onCheckedChange = { checked ->
                        onUseAuthAgentChange(if (checked) "confirm" else "yes")
                    },
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SwitchPreference(
                title = stringResource(Res.string.hostpref_compression_title),
                summary = stringResource(Res.string.hostpref_compression_summary),
                checked = uiState.compression,
                onCheckedChange = onCompressionChange,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SwitchPreference(
                title = stringResource(Res.string.hostpref_wantsession_title),
                summary = stringResource(Res.string.hostpref_wantsession_summary),
                checked = uiState.wantSession,
                onCheckedChange = onWantSessionChange,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SwitchPreference(
                title = stringResource(Res.string.hostpref_stayconnected_title),
                summary = stringResource(Res.string.hostpref_stayconnected_summary),
                checked = uiState.stayConnected,
                onCheckedChange = onStayConnectedChange,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            SwitchPreference(
                title = stringResource(Res.string.hostpref_quickdisconnect_title),
                summary = stringResource(Res.string.hostpref_quickdisconnect_summary),
                checked = uiState.quickDisconnect,
                onCheckedChange = onQuickDisconnectChange,
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))
            OutlinedTextField(
                value = uiState.postLogin,
                onValueChange = onPostLoginChange,
                label = { Text(stringResource(Res.string.hostpref_postlogin_title)) },
                supportingText = { Text(stringResource(Res.string.hostpref_postlogin_summary)) },
                minLines = 3,
                maxLines = 8,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ColorSelector(
    selectedColor: String,
    onColorSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val iconColors = getIconColors()

    val selectedDisplayName = iconColors.find { it.hexValue.equals(selectedColor, ignoreCase = true) }?.localizedName
        ?: iconColors.find { it.englishName.equals(selectedColor, ignoreCase = true) }?.localizedName
        ?: selectedColor

    Column(modifier = modifier) {
        Text(
            text = stringResource(Res.string.hostpref_color_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            OutlinedTextField(
                value = selectedDisplayName,
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                },
                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )

            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                iconColors.forEach { color ->
                    DropdownMenuItem(
                        text = { Text(color.localizedName) },
                        onClick = {
                            onColorSelect(color.hexValue)
                            expanded = false
                        },
                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PubkeySelector(
    pubkeyId: Long,
    availablePubkeys: List<Pubkey>,
    onPubkeySelect: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    val defaultOptions = listOf(
        stringResource(Res.string.list_pubkeyids_any) to -1L,
        stringResource(Res.string.list_pubkeyids_none) to -2L,
    )

    val pubkeyOptions = availablePubkeys.map { pubkey ->
        pubkey.nickname to pubkey.id
    }

    val allOptions = defaultOptions + pubkeyOptions

    Column(modifier = modifier) {
        Text(
            text = stringResource(Res.string.hostpref_pubkeyid_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            OutlinedTextField(
                value = when (pubkeyId) {
                    -1L -> stringResource(Res.string.list_pubkeyids_any)
                    -2L -> stringResource(Res.string.list_pubkeyids_none)
                    else -> {
                        val selectedPubkey = availablePubkeys.find { it.id == pubkeyId }
                        selectedPubkey?.nickname ?: stringResource(Res.string.pubkey_unknown)
                    }
                },
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                },
                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )

            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                allOptions.forEach { (label, id) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            onPubkeySelect(id)
                            expanded = false
                        },
                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileSelector(
    profileId: Long?,
    availableProfiles: List<Profile>,
    onProfileSelect: (Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(modifier = modifier) {
        Text(
            text = stringResource(Res.string.hostpref_profile_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text = stringResource(Res.string.hostpref_profile_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            OutlinedTextField(
                value = when {
                    profileId == null -> stringResource(Res.string.hostpref_profile_none)
                    else -> {
                        val selectedProfile = availableProfiles.find { it.id == profileId }
                        selectedProfile?.name ?: stringResource(Res.string.hostpref_profile_none)
                    }
                },
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                },
                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )

            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.hostpref_profile_none)) },
                    onClick = {
                        onProfileSelect(null)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )

                availableProfiles.forEach { profile ->
                    DropdownMenuItem(
                        text = { Text(profile.name) },
                        onClick = {
                            onProfileSelect(profile.id)
                            expanded = false
                        },
                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IpVersionSelector(
    ipVersion: String,
    onIpVersionSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    val options = listOf(
        "IPV4_AND_IPV6" to stringResource(Res.string.ipversion_auto),
        "IPV4_ONLY" to stringResource(Res.string.ipversion_ipv4),
        "IPV6_ONLY" to stringResource(Res.string.ipversion_ipv6),
    )

    val displayLabel = options.find { it.first == ipVersion }?.second ?: stringResource(Res.string.ipversion_auto)

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = displayLabel,
            onValueChange = {},
            label = { Text(stringResource(Res.string.hostpref_ipversion_title)) },
            readOnly = true,
            singleLine = true,
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )

        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { (value, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        onIpVersionSelect(value)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JumpHostSelector(
    jumpHostId: Long?,
    availableJumpHosts: List<Host>,
    onJumpHostSelect: (Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(modifier = modifier) {
        Text(
            text = stringResource(Res.string.hostpref_jumphost_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Text(
            text = stringResource(Res.string.hostpref_jumphost_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = { expanded = it },
        ) {
            OutlinedTextField(
                value = when {
                    jumpHostId == null || jumpHostId <= 0 -> stringResource(Res.string.list_jumphost_none)
                    else -> {
                        val selectedHost = availableJumpHosts.find { it.id == jumpHostId }
                        selectedHost?.nickname ?: stringResource(Res.string.list_jumphost_none)
                    }
                },
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                },
                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                modifier = Modifier
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth(),
            )

            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.list_jumphost_none)) },
                    onClick = {
                        onJumpHostSelect(null)
                        expanded = false
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )

                availableJumpHosts.forEach { host ->
                    DropdownMenuItem(
                        text = { Text(host.nickname) },
                        onClick = {
                            onJumpHostSelect(host.id)
                            expanded = false
                        },
                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                    )
                }
            }
        }
    }
}

@Composable
private fun SwitchPreference(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
