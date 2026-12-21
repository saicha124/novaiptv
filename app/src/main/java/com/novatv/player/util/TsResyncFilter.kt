package com.novatv.player.util

/**
 * Resynchronisation légère MPEG-TS (paquets de 188 octets commençant par `0x47`).
 *
 * Lors d'une reconnexion amont en plein direct, les premiers octets peuvent être
 * tronqués et casser l'alignement du décodeur matériel (Amlogic S905X). Ce filtre
 * cherche un alignement propre sur `0x47` avant d'écrire dans l'anneau `LiveDvr`.
 */
object TsResyncFilter {
    const val PACKET_SIZE = 188
    const val SYNC_BYTE: Byte = 0x47

    /**
     * Retourne l'offset absolu (dans `[off, off + len)`) du premier paquet TS
     * valide aligné sur `0x47` (3 octets `0x47` consécutifs espacés de 188 o,
     * ou 2 si le tampon est court), ou `-1` si aucun alignement n'est trouvé.
     */
    fun findSyncOffset(buf: ByteArray, off: Int, len: Int): Int {
        if (len <= 0 || off < 0 || off + len > buf.size) return -1
        val end = off + len
        if (len < PACKET_SIZE * 2) return -1
        val needTriplet = len >= PACKET_SIZE * 3
        val lastStart = end - if (needTriplet) PACKET_SIZE * 2 + 1 else PACKET_SIZE + 1
        var i = off
        while (i <= lastStart) {
            if (buf[i] == SYNC_BYTE && buf[i + PACKET_SIZE] == SYNC_BYTE) {
                if (!needTriplet || buf[i + PACKET_SIZE * 2] == SYNC_BYTE) {
                    return i
                }
            }
            i++
        }
        return -1
    }
}
