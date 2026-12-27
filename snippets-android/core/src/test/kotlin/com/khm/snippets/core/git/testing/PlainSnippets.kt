package com.khm.snippets.core.git.testing

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/** `plainEnvelope` in `Tests/Core/GitPlainTextTests.swift`. */
fun plainEnvelope(
    id: UUID = UUID.randomUUID(),
    name: String = "Greeting",
    keyword: String = "hi",
    content: String = "Hello there!",
    tags: List<String> = listOf("work"),
    ms: Long = 1_786_579_200_000,
    device: String = "a1b2c3d4",
): SyncEnvelope = SyncEnvelope(
    id = id, hlc = Hlc.of(ms, 3, device), origin = device, secure = false, deleted = false,
    fields = SyncEnvelope.Fields(
        name = name, keyword = keyword, content = content.toByteArray(), tags = tags, isEnabled = true,
        isPinned = false, createdAt = 800_000_000.125, updatedAt = 810_000_000.5,
    ),
)

fun secureEnvelope(name: String, plaintext: String): SyncEnvelope = SyncEnvelope.secureRecord(
    id = UUID.randomUUID(), name = name, keyword = "pin", plaintext = plaintext.toByteArray(),
    createdAt = 800_000_000.0, updatedAt = 800_000_000.0, hlc = Hlc.of(5, 0, "a1b2c3d4"), origin = "a1b2c3d4",
)
