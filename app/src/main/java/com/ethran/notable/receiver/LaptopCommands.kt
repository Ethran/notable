package com.ethran.notable.receiver

/** What Android gives the group owner; the settings show the live one once the network is up. */
const val DEFAULT_DIRECT_ADDRESS = "192.168.49.1"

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

/**
 * What to run on a Linux computer to join the Wi-Fi Direct network and push `paper.pdf`; "…" until
 * the network has a name and password.
 *
 * The inputs are checked first: `IFACE` must name an existing interface. Then a `notable-direct`
 * profile is updated in place, or made; nothing is deleted, and each step runs only if the one
 * before worked.
 */
fun directPushCommands(credentials: DirectCredentials?, token: String, address: String): String {
    if (credentials == null) return "…"
    val port = PdfReceiver.PORT
    val d = '$'
    return """
        : "${d}{IFACE:?set IFACE=<your second Wi-Fi interface>}" && ip link show "${d}IFACE" >/dev/null && \
        S=(802-11-wireless.ssid ${credentials.name} wifi-sec.key-mgmt wpa-psk \
          wifi-sec.psk ${credentials.passphrase} ipv4.never-default yes ipv6.method disabled \
          connection.zone block connection.permissions "user:${d}USER") && \
        { nmcli con modify notable-direct connection.interface-name "${d}IFACE" "${d}{S[@]}" 2>/dev/null || \
          nmcli con add type wifi ifname "${d}IFACE" con-name notable-direct "${d}{S[@]}"; } && \
        nmcli con up notable-direct && \
        curl -q --noproxy '*' --interface "if!${d}IFACE" -T paper.pdf -H "Expect:" \
          -H "Authorization: Bearer $token" \
          "http://$address:$port/pdf?name=paper.pdf"
    """.trimIndent()
}
