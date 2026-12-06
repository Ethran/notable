package com.ethran.notable.receiver

/** What to run on the computer to push `paper.pdf` over USB, with [token] filled in. */
fun usbPushCommands(token: String): String {
    val port = PdfReceiver.PORT
    return """
        adb forward tcp:$port tcp:$port && \
        curl -q --noproxy '*' -T paper.pdf -H "Expect:" \
          -H "Authorization: Bearer $token" \
          "http://localhost:$port/pdf?name=paper.pdf"
    """.trimIndent()
}

/** The computer's second Wi-Fi interface for the tablet's network, named in both commands. */
private const val DIRECT_IFACE = "notable0"

/**
 * What to run once on Linux to join the network; an ellipsis until it has a name and password.
 *
 * Each step runs only if the one before worked: the interface must exist, then the
 * `notable-direct` profile is made again with the current name and password, and brought up. The
 * profile never becomes the default route. Its zone is firewalld's `block`, which refuses
 * connections from the tablet only where firewalld runs (Fedora's default; Ubuntu uses ufw).
 */
fun directJoinCommands(credentials: DirectCredentials?): String {
    if (credentials == null) return "…"
    val d = '$'
    return """
        # Once per boot, a second Wi-Fi interface keeps your internet (find <wifi> with: iw dev):
        # sudo iw dev <wifi> interface add $DIRECT_IFACE type managed
        ip link show $DIRECT_IFACE >/dev/null && \
        { nmcli con delete notable-direct >/dev/null 2>&1; \
          nmcli con add type wifi ifname $DIRECT_IFACE con-name notable-direct ssid ${credentials.name} \
            wifi-sec.key-mgmt wpa-psk wifi-sec.psk ${credentials.passphrase} ipv4.never-default yes \
            ipv6.method disabled connection.zone block connection.permissions "user:${d}USER"; } && \
        nmcli --wait 15 con up notable-direct
    """.trimIndent()
}

/**
 * What to run on the computer to push `paper.pdf` over Wi-Fi Direct; an ellipsis until the token and the
 * group's address are known.
 *
 * Sent only over [DIRECT_IFACE]: while the computer isn't joined, the token must not go out its
 * other network to whatever answers at the group's address there. `if!` makes curl fail instead.
 * Single-quoted, as `!` in double quotes is history expansion in an interactive Bash.
 */
fun directPushCommands(token: String?, address: String?): String {
    if (token == null || address == null) return "…"
    val port = PdfReceiver.PORT
    return """
        curl -q --noproxy '*' --interface 'if!$DIRECT_IFACE' -T paper.pdf -H "Expect:" \
          -H "Authorization: Bearer $token" \
          "http://$address:$port/pdf?name=paper.pdf"
    """.trimIndent()
}
