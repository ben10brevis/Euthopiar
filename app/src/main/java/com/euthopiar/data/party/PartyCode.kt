package com.euthopiar.data.party

import java.security.SecureRandom

object PartyCode {
    private val random = SecureRandom()

    fun generateCode(length: Int = 3): String = buildString(length) {
        repeat(length) { index ->
            val digit = if (index == 0 && length > 1) 1 + random.nextInt(9) else random.nextInt(10)
            append(digit)
        }
    }

    fun normalize(raw: String): String =
        raw.trim().uppercase().filter { it.isDigit() || it in 'A'..'Z' }
}
