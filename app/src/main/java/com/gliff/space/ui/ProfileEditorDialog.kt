package com.gliff.space.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.gliff.space.R
import com.gliff.space.core.HostProfile
import com.gliff.space.core.RemoteCommandUtils
import com.gliff.space.core.TransportType
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.UUID

/**
 * Dialog for creating or editing a saved SSH or TCP dev host profile.
 */
class ProfileEditorDialog(
    private val activity: Activity,
    private val existing: HostProfile?,
    private val onPickKeyFile: (onKeyLoaded: (String) -> Unit) -> Unit,
    private val onSave: (profile: HostProfile, connectNow: Boolean) -> Unit,
    private val onDelete: ((HostProfile) -> Unit)? = null
) {
    fun show() {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_profile_editor, null)

        val inputName = view.findViewById<EditText>(R.id.inputName)
        val transportGroup = view.findViewById<RadioGroup>(R.id.transportGroup)
        val radioSsh = view.findViewById<RadioButton>(R.id.radioSsh)
        val radioTcp = view.findViewById<RadioButton>(R.id.radioTcp)
        val inputHost = view.findViewById<EditText>(R.id.inputHost)
        val inputPort = view.findViewById<EditText>(R.id.inputPort)
        val sshFields = view.findViewById<LinearLayout>(R.id.sshFieldsContainer)
        val inputUsername = view.findViewById<EditText>(R.id.inputUsername)
        val displayModeGroup = view.findViewById<RadioGroup>(R.id.displayModeGroup)
        val radioModeMirror = view.findViewById<RadioButton>(R.id.radioModeMirror)
        val radioModeHeadless = view.findViewById<RadioButton>(R.id.radioModeHeadless)
        val inputRemoteCommand = view.findViewById<EditText>(R.id.inputRemoteCommand)
        val inputPrivateKey = view.findViewById<EditText>(R.id.inputPrivateKey)
        val inputPassphrase = view.findViewById<EditText>(R.id.inputPassphrase)
        val inputPassword = view.findViewById<EditText>(R.id.inputPassword)
        val btnImportKey = view.findViewById<Button>(R.id.btnImportKey)
        val textFingerprint = view.findViewById<TextView>(R.id.textFingerprint)

        var currentFingerprint = existing?.hostKeyFingerprint ?: ""
        var syncingDisplayMode = false

        if (existing != null) {
            inputName.setText(existing.name)
            inputHost.setText(existing.host)
            inputPort.setText(existing.port.toString())
            inputUsername.setText(existing.username)
            inputRemoteCommand.setText(existing.remoteCommand)
            if (RemoteCommandUtils.isHeadless(existing.remoteCommand)) {
                radioModeHeadless.isChecked = true
            } else {
                radioModeMirror.isChecked = true
            }
            inputPrivateKey.setText(existing.privateKeyPem)
            inputPassphrase.setText(existing.passphrase)
            inputPassword.setText(existing.password)
            if (existing.transportType == TransportType.TCP) {
                radioTcp.isChecked = true
                sshFields.visibility = View.GONE
            } else {
                radioSsh.isChecked = true
                sshFields.visibility = View.VISIBLE
            }
            if (currentFingerprint.isNotEmpty()) {
                textFingerprint.visibility = View.VISIBLE
                textFingerprint.text = "Pinned host key: $currentFingerprint (tap to reset)"
                textFingerprint.setOnClickListener {
                    currentFingerprint = ""
                    textFingerprint.text = "Host key pin cleared (will trust on next connect)"
                }
            }
        }

        displayModeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (syncingDisplayMode) return@setOnCheckedChangeListener
            syncingDisplayMode = true
            val current = inputRemoteCommand.text.toString()
            val updated = if (checkedId == R.id.radioModeHeadless) {
                RemoteCommandUtils.toHeadless(current)
            } else {
                RemoteCommandUtils.toMirror(current)
            }
            if (updated != current) {
                inputRemoteCommand.setText(updated)
                inputRemoteCommand.setSelection(updated.length)
            }
            syncingDisplayMode = false
        }

        inputRemoteCommand.doAfterTextChanged { editable ->
            if (syncingDisplayMode) return@doAfterTextChanged
            syncingDisplayMode = true
            val isHeadless = RemoteCommandUtils.isHeadless(editable?.toString().orEmpty())
            val targetId = if (isHeadless) R.id.radioModeHeadless else R.id.radioModeMirror
            if (displayModeGroup.checkedRadioButtonId != targetId) {
                displayModeGroup.check(targetId)
            }
            syncingDisplayMode = false
        }

        transportGroup.setOnCheckedChangeListener { _, checkedId ->
            val isSsh = checkedId == R.id.radioSsh
            sshFields.visibility = if (isSsh) View.VISIBLE else View.GONE
            val currentPort = inputPort.text.toString().trim()
            if (isSsh && (currentPort.isEmpty() || currentPort == "9000")) {
                inputPort.setText("22")
            } else if (!isSsh && (currentPort.isEmpty() || currentPort == "22")) {
                inputPort.setText("9000")
            }
        }

        btnImportKey.setOnClickListener {
            onPickKeyFile { keyPem ->
                inputPrivateKey.setText(keyPem)
            }
        }

        fun buildProfileOrNull(): HostProfile? {
            val host = inputHost.text.toString().trim()
            if (host.isEmpty()) {
                Toast.makeText(activity, "Host / IP is required", Toast.LENGTH_SHORT).show()
                return null
            }
            val isSsh = radioSsh.isChecked
            val defaultPort = if (isSsh) 22 else 9000
            val port = inputPort.text.toString().trim().toIntOrNull()?.coerceIn(1, 65535) ?: defaultPort
            val username = inputUsername.text.toString().trim()
            if (isSsh && username.isEmpty()) {
                Toast.makeText(activity, "SSH username is required", Toast.LENGTH_SHORT).show()
                return null
            }
            val remoteCmd = inputRemoteCommand.text.toString().trim().ifEmpty {
                HostProfile.DEFAULT_REMOTE_COMMAND
            }
            val wasHeadless = existing != null && RemoteCommandUtils.isHeadless(existing.remoteCommand)
            val isNowHeadless = RemoteCommandUtils.isHeadless(remoteCmd)
            val modeChanged = existing != null && (wasHeadless != isNowHeadless)
            return HostProfile(
                id = existing?.id ?: UUID.randomUUID().toString(),
                name = inputName.text.toString().trim(),
                transportType = if (isSsh) TransportType.SSH else TransportType.TCP,
                host = host,
                port = port,
                username = username,
                remoteCommand = remoteCmd,
                privateKeyPem = inputPrivateKey.text.toString(),
                passphrase = inputPassphrase.text.toString(),
                password = inputPassword.text.toString(),
                hostKeyFingerprint = currentFingerprint,
                resolutionMode = if (modeChanged) {
                    com.gliff.space.core.ResolutionMode.MATCH_COMPUTER
                } else {
                    existing?.resolutionMode ?: com.gliff.space.core.ResolutionMode.MATCH_COMPUTER
                },
                fixedWidth = existing?.fixedWidth ?: HostProfile.DEFAULT_COMPUTER_WIDTH,
                fixedHeight = existing?.fixedHeight ?: HostProfile.DEFAULT_COMPUTER_HEIGHT,
                fixedScale = existing?.fixedScale ?: HostProfile.DEFAULT_COMPUTER_SCALE
            )
        }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(if (existing == null) "Add Gliff Host" else "Edit Host")
            .setView(view)
            .setPositiveButton(R.string.save_and_connect, null)
            .setNegativeButton(R.string.cancel, null)

        if (existing != null && onDelete != null) {
            builder.setNeutralButton(R.string.delete_host) { _, _ ->
                onDelete.invoke(existing)
            }
        } else {
            builder.setNeutralButton(R.string.save, null)
        }

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val profile = buildProfileOrNull() ?: return@setOnClickListener
                onSave(profile, true)
                dialog.dismiss()
            }
            if (existing == null) {
                dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    val profile = buildProfileOrNull() ?: return@setOnClickListener
                    onSave(profile, false)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
}
