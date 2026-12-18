package com.eleventv.tv.data.nfs

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * NFS 传输层的并发取消与 XDR 边界回归（审查 2.2.27）：
 * - close() 不能被阻塞在 socket 读上的 call() 挡住（否则退出播放/取消扫描会卡到读超时）
 * - XdrReader 的越界判断不能因 Int 加法溢出而失效
 */
class NfsProtocolTest {

    @Test
    fun `close 立即打断阻塞中的 RPC 调用而不等读超时`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use {
                    accepted.countDown()
                    hold.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val conn = RpcConnection.open(
            host = "127.0.0.1",
            port = server.localPort,
            connectTimeoutMs = 2_000,
            readTimeoutMs = 10_000,
            label = "test",
        )
        try {
            assertTrue("服务器未接受连接", accepted.await(2, TimeUnit.SECONDS))

            val started = CountDownLatch(1)
            val callerError = AtomicReference<Throwable?>(null)
            val caller = thread(isDaemon = true) {
                started.countDown()
                try {
                    // 服务端只收不答：这条调用会阻塞在 socket 读上，直到读超时或连接被 close
                    conn.call(100003, 3, 1, null, ByteArray(0), opLabel = "test")
                } catch (e: Throwable) {
                    callerError.set(e)
                }
            }
            assertTrue("调用线程未启动", started.await(2, TimeUnit.SECONDS))
            Thread.sleep(150)

            val begin = System.nanoTime()
            conn.close()
            val closeMs = (System.nanoTime() - begin) / 1_000_000
            assertTrue("close() 阻塞了 ${closeMs}ms，应直接关 socket 唤醒阻塞读", closeMs < 1_000)

            caller.join(2_000)
            assertFalse("close() 后阻塞中的调用应立即结束", caller.isAlive)
            assertTrue("调用应以 NfsException 收场：${callerError.get()}", callerError.get() is NfsException)
        } finally {
            hold.countDown()
            runCatching { conn.close() }
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `XdrReader 越界检查不会被整数溢出绕过`() {
        val r = XdrReader(ByteArray(4), start = 2)
        try {
            r.skip(Int.MAX_VALUE - 1)
            fail("超大 skip 应被拒绝")
        } catch (e: NfsException) {
            assertEquals(0, e.nfsStatus)
        }
        assertEquals(2, r.remaining)
    }

    @Test
    fun `opaqueInto 的偏移检查不会被整数溢出绕过`() {
        val data = XdrWriter().apply { u32(1) }.raw() + byteArrayOf(0x41, 0, 0, 0)
        val r = XdrReader(data)
        try {
            r.opaqueInto(ByteArray(4), dstOffset = Int.MAX_VALUE, copyBytes = 1, maxBytes = 1024)
            fail("超大 dstOffset 应被拒绝")
        } catch (e: NfsException) {
            assertEquals(0, e.nfsStatus)
        }
    }
}
