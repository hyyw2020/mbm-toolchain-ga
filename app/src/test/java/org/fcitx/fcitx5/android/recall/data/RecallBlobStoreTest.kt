/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Mixed Bug Method Contributors
 *
 * v1.0.92 回归单测：RecallBlobStore 遗留明文 blob 的惰性迁移。
 *
 * 真 bug：[RecallBlobStore.writeTo] 的 KDoc 明确承诺「dedup 命中遗留明文时顺手
 * 改写为密文（惰性迁移）」，与主输入法同构的 ClipboardBlobStore.writeTo 及
 * 其单测 `legacy plaintext is lazily migrated on dedup hit` 口径一致；但实现只
 * 判断 `target.exists()` 就丢弃本次临时文件，从不检查已存在文件到底是密文还是
 * v1.0.33 及以前写入的遗留明文。结果：升级后再次捕获到同内容文本时，明文文件
 * 永远不会被改写为密文，PRIVACY.txt 的「blob 静态 AES-256-GCM 加密」承诺对这批
 * 历史文件长期落空（且读取端把遗留明文原样返回，问题不会自行暴露）。
 *
 * 修复判据与 ClipboardBlobStore 相同：仅当已存在文件长度等于密文封装长度
 * （encodedLength）才视为同内容密文去重；否则用本次写入的密文覆写。
 */
package org.fcitx.fcitx5.android.recall.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.SecureRandom

class RecallBlobStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }

    private fun readAll(d: File, sha: String, k: ByteArray? = null): ByteArray =
        RecallBlobStore.openIn(d, sha, k)!!.use { it.readBytes() }

    @Test
    fun `legacy plaintext is lazily migrated on dedup hit`() {
        val d = tmp.newFolder("recall_blobs")
        val bytes = "升级前的明文捕获内容".repeat(2000).toByteArray() // 约 60KB，多字节 UTF-8
        // v1.0.33 及以前：无密钥写入 = 明文落盘（无 cipher magic 头）
        val legacy = RecallBlobStore.writeTo(d, ByteArrayInputStream(bytes), null)
        val file = File(d, "${legacy.sha256}.bin")
        assertEquals("legacy file is plaintext", bytes.size.toLong(), file.length())
        // 升级后再次捕获同内容（带密钥写入）：dedup 命中必须就地把明文改写为密文
        val again = RecallBlobStore.writeTo(d, ByteArrayInputStream(bytes), key)
        assertEquals(legacy.sha256, again.sha256)
        assertEquals(bytes.size.toLong(), again.byteLen)
        assertEquals(
            "migrated to ciphertext",
            StreamingFileCipher.encodedLength(bytes.size.toLong()),
            file.length()
        )
        // 迁移后读取端仍须逐字节还原原文
        assertArrayEquals(bytes, readAll(d, again.sha256, key))
        assertEquals(0, RecallBlobStore.cleanupTmpFilesIn(d))
    }

    @Test
    fun `encrypted blob is deduped without rewrite`() {
        val d = tmp.newFolder("recall_blobs_enc")
        val bytes = "已加密的捕获内容".repeat(1500).toByteArray()
        val first = RecallBlobStore.writeTo(d, ByteArrayInputStream(bytes), key)
        val file = File(d, "${first.sha256}.bin")
        val cipherLen = StreamingFileCipher.encodedLength(bytes.size.toLong())
        assertEquals(cipherLen, file.length())
        // 同内容再次写入：长度等于密文封装长度 → 去重命中，不应覆写（密文逐字节不变）
        val snapshot = file.readBytes()
        val second = RecallBlobStore.writeTo(d, ByteArrayInputStream(bytes), key)
        assertEquals(first.sha256, second.sha256)
        assertEquals(cipherLen, file.length())
        assertArrayEquals(snapshot, file.readBytes())
        assertArrayEquals(bytes, readAll(d, second.sha256, key))
        assertEquals(0, RecallBlobStore.cleanupTmpFilesIn(d))
    }

    @Test
    fun `legacy plaintext stays readable with key`() {
        val d = tmp.newFolder("recall_blobs_legacy_read")
        val bytes = "升级前的明文捕获内容".repeat(100).toByteArray()
        val legacy = RecallBlobStore.writeTo(d, ByteArrayInputStream(bytes), null)
        // 带密钥打开遗留明文：自动识别为非密文，原样返回（升级不丢数据）
        assertArrayEquals(bytes, readAll(d, legacy.sha256, key))
        assertTrue(File(d, "${legacy.sha256}.bin").exists())
    }
}
