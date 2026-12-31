package com.gameconnector.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import androidx.core.widget.doAfterTextChanged
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.gameconnector.companion.EndpointKind
import com.gameconnector.companion.HostEndpoint
import com.gameconnector.companion.HostSession
import com.gameconnector.companion.QrPairParser
import com.gameconnector.gamepad.dialog

internal val EndpointKind.shortBadge: String
    get() = when (this) {
        EndpointKind.LAN -> "局域网"
        EndpointKind.IPV6 -> "原生 IPv6 直连"
        EndpointKind.VPN -> "VPN"
        EndpointKind.P2P -> "5G P2P"
        EndpointKind.REMOTE -> "远程"
    }

internal val EndpointKind.badge: String
    get() = when (this) {
        EndpointKind.LAN -> "局域网直连"
        EndpointKind.IPV6 -> shortBadge
        EndpointKind.VPN -> "异地组网 (VPN)"
        EndpointKind.P2P -> "5G 内置穿透"
        EndpointKind.REMOTE -> "公网直连 (远程)"
    }

internal fun Context.showRemoteEndpointDialog(host: HostSession, save: (HostEndpoint?) -> Unit) {
    val custom = host.customEndpoint
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val inset = ConnectorDesign.dp(context, 24)
        setPadding(inset, inset, inset, 0)
    }
    body.addView(TextView(this).apply {
        textSize = 13f
        setTextColor(ConnectorDesign.TEXT_MUTED)
        background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_SUBTLE, 14, 0)
        val pad = ConnectorDesign.dp(context, 12)
        setPadding(pad, pad, pad, pad)
        text = host.endpoints.sortedBy { it.kind }.joinToString("\n") { endpoint ->
            val kind = when (endpoint.kind) {
                EndpointKind.LAN -> "LAN"
                EndpointKind.VPN -> "VPN"
                EndpointKind.P2P, EndpointKind.IPV6 -> endpoint.kind.badge
                EndpointKind.REMOTE -> "远程"
            }
            val tags = listOfNotNull(kind, "自定义".takeIf { endpoint == custom },
                "当前".takeIf { endpoint == host.activeEndpoint })
            "${tags.joinToString(" · ")}  ${endpoint.origin}  /  Apollo ${endpoint.apolloPort}"
        }
    })
    fun field(hint: String, value: String, type: Int) = EditText(this).apply {
        this.hint = hint
        setTextColor(ConnectorDesign.TEXT_PRIMARY)
        setHintTextColor(ConnectorDesign.TEXT_MUTED)
        textSize = 15f
        backgroundTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(ConnectorDesign.ACCENT_BLUE, ConnectorDesign.BORDER_ELEVATED))
        inputType = type
        setSingleLine()
        setText(value)
        body.addView(this)
    }
    val address = field("公网 IP、DDNS 或 VPN IP", custom?.address.orEmpty(),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    val companion = field("PC Hub 端口", (custom?.companionPort ?: 19528).toString(), InputType.TYPE_CLASS_NUMBER)
    val apollo = field("Apollo 端口", (custom?.apolloPort ?: 47989).toString(), InputType.TYPE_CLASS_NUMBER)
    val https = CheckBox(this).apply {
        text = "使用 HTTPS 连接 PC Hub"
        setTextColor(ConnectorDesign.TEXT_PRIMARY)
        buttonTintList = ColorStateList.valueOf(ConnectorDesign.ACCENT_BLUE)
        isChecked = custom?.scheme != "http"
        body.addView(this)
    }
    fun updateHttpsControl() {
        https.isEnabled = QrPairParser.vpn(address.text.toString().trim())
        https.alpha = if (https.isEnabled) 1f else .65f
        if (!https.isEnabled) https.isChecked = true
    }
    updateHttpsControl()
    address.doAfterTextChanged { updateHttpsControl() }
    val builder = dialog().setTitle("远程地址").setView(ScrollView(this).apply { addView(body) })
        .setPositiveButton("保存", null)
        .setNegativeButton("取消", null)
    if (custom != null) builder.setNeutralButton("移除自定义") { _, _ -> save(null) }
    val shown = builder.show()
    if (custom != null) shown.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(ConnectorDesign.DANGER_RED)
    shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val value = address.text.toString().trim()
        val port = companion.text.toString().toIntOrNull()
        val apolloPort = apollo.text.toString().toIntOrNull()
        when {
            !QrPairParser.validHost(value) -> address.error = "请输入有效的 IP 或域名"
            port == null || port !in 1..65535 -> companion.error = "请输入 1–65535 范围内的端口"
            apolloPort == null || apolloPort !in 1..65535 -> apollo.error = "请输入 1–65535 范围内的端口"
            else -> {
                val kind = if (QrPairParser.vpn(value)) EndpointKind.VPN else EndpointKind.REMOTE
                save(HostEndpoint(value.lowercase(java.util.Locale.ROOT), port, apolloPort,
                    if (kind == EndpointKind.REMOTE || https.isChecked) "https" else "http", kind))
                shown.dismiss()
            }
        }
    }
}
