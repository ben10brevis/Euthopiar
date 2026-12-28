package com.euthopiar.data.party

import java.security.SecureRandom

object PartyCode {
    private const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private val random = SecureRandom()

    fun generateCode(length: Int = 6): String = buildString(length) {
        repeat(length) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
    }

    fun normalize(raw: String): String =
        raw.trim().uppercase().filter { it in ALPHABET || it.isDigit() }
}
