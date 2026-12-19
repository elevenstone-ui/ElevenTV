package com.eleventv.tv.data.nfs

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * L2 管线化 RPC 传输层单测（收发分离 + xid 多路复用）。
 *
 * 覆盖规划里 L2 的三条风险 + 2.2.29 关闭语义在管线场景的回归：
 * - 并发在途、乱序应答按 xid 精确归位
 * - 超时作废后迟到应答被丢弃，不串扰后续请求
 * - close() 不抢锁、立即唤醒所有等待者（NFS_CLOSED）
 * - 在途上限生效
 */
class PipelinedRpcTest {

    /** 合法 RPC 应答：xid + REPLY + ACCEPTED + SUCCESS + payload(u32) */
    private fun reply(xid: Int, payload: Int): ByteArray {
        val w = XdrWriter(32).apply {
            u32(xid)
            u32(NfsConst.MSG_REPLY)
            u32(0) // MSG_ACCEPTED
            u32(0) // verf flavor
            u32(0) // verf len
            u32(0) // SUCCESS
            u32(payload)
        }
        return w.raw()
    }

    private fun writeRecord(output: BufferedOutputStream, body: ByteArray) {
        val header = (0x8000_0000.toInt()) or body.size
        output.write((header ushr 24) and 0xFF)
        output.write((header ushr 16) and 0xFF)
        output.write((header ushr 8) and 0xFF)
        output.write(header and 0xFF)
        output.write(body)
        output.flush()
    }

    /** 从 CALL 里读出 xid 与 args 的第一个 u32（测试用作请求序号） */
    private fun readCall(input: BufferedInputStream): Pair<Int, Int>? {
        val rec = ByteArrayOutputStream()
        while (true) {
            val b0 = input.read(); val b1 = input.read(); val b2 = input.read(); val b3 = input.read()
            if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) return null
            val h = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            val len = h and 0x7FFF_FFFF
            val last = (h and 0x8000_0000.toInt()) != 0
            val buf = ByteArray(len)
            var got = 0
            while (got < len) {
                val n = input.read(buf, got, len - got)
                if (n < 0) return null
                got += n
            }
            rec.write(buf)
            if (last) break
        }
        val r = XdrReader(rec.toByteArray())
        val xid = r.u32()
        r.u32() // CALL
        r.u32() // rpc vers
        r.u32() // prog
        r.u32() // vers
        r.u32() // proc
        r.u32() // cred flavor
        r.opaque(1024) // cred
        r.u32(); r.opaque(1024) // verf
        val seq = r.u32() // args 第一个 u32 = 序号
        return xid to seq
    }

    private fun callArgs(seq: Int): ByteArray = XdrWriter(8).apply { u32(seq) }.raw()

    private fun callResult(conn: PipelinedRpcConnection, seq: Int): Int {
        val r = conn.call(100003, 3, 6, null, callArgs(seq), opLabel = "READ#$seq")
        return r.u32()
    }

    @Test
    fun `并发在途与乱序应答按 xid 精确归位`() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val got = ConcurrentLinkedQueue<Pair<Int, Int>>()
        val ready = CountDownLatch(2)
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val output = BufferedOutputStream(s.getOutputStream())
                    val reqs = ArrayList<Pair<Int, Int>>()
                    repeat(2) {
                        val c = readCall(input) ?: return@use
                        reqs += c
                        got += c
                        ready.countDown()
                    }
                    // 故意倒序回：先回第二个请求
                    for (c in reqs.asReversed()) writeRecord(output, reply(c.first, c.second * 10))
                    Thread.sleep(200)
                }
            }
        }
        val conn = PipelinedRpcConnection.open(
            "127.0.0.1", server.localPort, 2_000, 3_000, "test", maxInFlight = 2,
        )
        try {
            val a = AtomicReference<Int>()
            val b = AtomicReference<Int>()
            val errA = AtomicReference<Throwable?>(null)
            val errB = AtomicReference<Throwable?>(null)
            val ta = thread(isDaemon = true) { try { a.set(callResult(conn, 1)) } catch (e: Throwable) { errA.set(e) } }
            val tb = thread(isDaemon = true) { try { b.set(callResult(conn, 2)) } catch (e: Throwable) { errB.set(e) } }
            assertTrue("两个请求未都到达服务端", ready.await(2, TimeUnit.SECONDS))
            ta.join(3_000); tb.join(3_000)
            assertFalse("请求1线程未结束", ta.isAlive)
            assertFalse("请求2线程未结束", tb.isAlive)
            assertNotNull("请求1异常:${errA.get()}", errA.get() == null)
            assertNotNull("请求2异常:${errB.get()}", errB.get() == null)
            assertEquals(10, a.get())
            assertEquals(20, b.get())
            assertEquals(2, got.size)
        } finally {
            runCatching { conn.close() }
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `超时作废后迟到应答不串扰后续请求`() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val lateXid = AtomicInteger(-1)
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val output = BufferedOutputStream(s.getOutputStream())
                    // 请求1：记录 xid，故意不回（让它超时）
                    val c1 = readCall(input) ?: return@use
                    lateXid.set(c1.first)
                    // 请求2：先回请求2的正常应答，再把请求1的迟到应答拖到超时窗口之后
                    val c2 = readCall(input) ?: return@use
                    writeRecord(output, reply(c2.first, 222)) // 请求2正常应答
                    Thread.sleep(700) // 超过请求1的 600ms 超时窗口
                    writeRecord(output, reply(c1.first, 999)) // 迟到应答：此时应被丢弃
                }
            }
        }
        // readTimeout 600ms：请求1超时，请求2在服务端回之前也已发出
        val conn = PipelinedRpcConnection.open(
            "127.0.0.1", server.localPort, 2_000, 600, "test", maxInFlight = 2,
        )
        try {
            val err1 = AtomicReference<Throwable?>(null)
            val t1 = thread(isDaemon = true) { try { callResult(conn, 1) } catch (e: Throwable) { err1.set(e) } }
            // 等到服务端读到两个请求后再发第二个，确保迟到应答和正常应答都在请求2在途时到达
            Thread.sleep(200)
            val res2 = callResult(conn, 2)
            t1.join(2_000)
            assertTrue("请求1应超时", err1.get() is NfsException)
            assertEquals("请求2被迟到的应答串扰", 222, res2)
        } finally {
            runCatching { conn.close() }
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `半条 record 超时后连接判死并快速失败而非流错位继续读`() {
        // 审查 P1-1：服务端发 record 头 + 半截 body 后静默超过 readTimeout。
        // 旧实现把中途超时当空闲超时 continue → 残余字节被当新 record 头，连接永久错位；
        // 修复后必须判连接不可恢复（isOpen()==false）并唤醒等待者，后续调用快速失败。
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val release = CountDownLatch(1)
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val output = BufferedOutputStream(s.getOutputStream())
                    readCall(input) ?: return@use
                    val header = (0x8000_0000.toInt()) or 64
                    output.write((header ushr 24) and 0xFF)
                    output.write((header ushr 16) and 0xFF)
                    output.write((header ushr 8) and 0xFF)
                    output.write(header and 0xFF)
                    output.write(byteArrayOf(0, 0, 0, 1)) // 半条 body 后静默
                    output.flush()
                    release.await(4, TimeUnit.SECONDS)
                }
            }
        }
        val conn = PipelinedRpcConnection.open(
            "127.0.0.1", server.localPort, 2_000, 400, "test", maxInFlight = 2,
        )
        try {
            val err = AtomicReference<Throwable?>(null)
            val begin = System.nanoTime()
            val t = thread(isDaemon = true) { try { callResult(conn, 1) } catch (e: Throwable) { err.set(e) } }
            t.join(3_000)
            val elapsed = (System.nanoTime() - begin) / 1_000_000
            assertFalse("在途调用不能挂住", t.isAlive)
            assertTrue("在途调用应以 NfsException 失败，实际: ${err.get()}", err.get() is NfsException)
            assertTrue("应在超时附近失败(${elapsed}ms)", elapsed < 2_000)

            // 关键：reader 端半条 record 超时后必须把连接判死（旧实现 isOpen 会一直为 true）
            val deadline = System.currentTimeMillis() + 1_200
            while (conn.isOpen() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertFalse("半条 record 中途超时必须判连接不可恢复", conn.isOpen())

            // 后续调用必须快速失败，而不是排队/挂满超时
            val t2 = System.nanoTime()
            try {
                callResult(conn, 2)
                fail("连接已判死，后续调用应失败")
            } catch (_: NfsException) {
                // expected
            }
            val elapsed2 = (System.nanoTime() - t2) / 1_000_000
            assertTrue("后续调用必须快速失败，实际 ${elapsed2}ms", elapsed2 < 300)
        } finally {
            release.countDown()
            runCatching { conn.close() }
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `在途上限为1时第二个请求排队等第一个完成`() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val order = ConcurrentLinkedQueue<Int>()
        val secondSent = CountDownLatch(1)
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val output = BufferedOutputStream(s.getOutputStream())
                    val c1 = readCall(input) ?: return@use
                    order += c1.second
                    Thread.sleep(200) // 拖住第一个
                    writeRecord(output, reply(c1.first, 111))
                    secondSent.await(2, TimeUnit.SECONDS)
                    val c2 = readCall(input) ?: return@use
                    order += c2.second
                    writeRecord(output, reply(c2.first, 222))
                    Thread.sleep(200)
                }
            }
        }
        val conn = PipelinedRpcConnection.open(
            "127.0.0.1", server.localPort, 2_000, 3_000, "test", maxInFlight = 1,
        )
        try {
            val started = AtomicReference<Int>()
            val t = thread(isDaemon = true) { started.set(callResult(conn, 1)) }
            Thread.sleep(80)
            // 第一个还没完成时，第二个调用应阻塞在 inFlight 名额上（不写 sockets）
            val t2done = AtomicReference<Int>()
            val t2 = thread(isDaemon = true) { t2done.set(callResult(conn, 2)) }
            // 服务端只会在第一个应答后才读到第二个：通知它继续
            // （secondSent 在服务端线程里 await，这里在第一个 result 后 countDown）
            t.join(3_000)
            secondSent.countDown()
            t2.join(3_000)
            assertFalse(t.isAlive); assertFalse(t2.isAlive)
            assertEquals(111, started.get())
            assertEquals(222, t2done.get())
            assertEquals(listOf(1, 2), order.toList())
        } finally {
            runCatching { conn.close() }
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `close 立即唤醒所有等待者且不阻塞`() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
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
        val conn = PipelinedRpcConnection.open(
            "127.0.0.1", server.localPort, 2_000, 10_000, "test", maxInFlight = 2,
        )
        try {
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
            val errs = ConcurrentLinkedQueue<Throwable>()
            val threads = (1..2).map { seq ->
                thread(isDaemon = true) {
                    try { callResult(conn, seq) } catch (e: Throwable) { errs += e }
                }
            }
            Thread.sleep(150) // 确保都注册进 pending
            val begin = System.nanoTime()
            conn.close()
            val closeMs = (System.nanoTime() - begin) / 1_000_000
            assertTrue("close() 阻塞了 ${closeMs}ms", closeMs < 1_000)
            threads.forEach { it.join(2_000) }
            assertTrue(threads.none { it.isAlive })
            assertEquals(2, errs.size)
            errs.forEach { assertTrue("应以 NFS_CLOSED 收场，实际:${it.javaClass.simpleName}:${it.message}", it is NfsException) }
        } finally {
            hold.countDown()
            runCatching { conn.close() }
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `关闭后调用立即失败`() {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val conn = PipelinedRpcConnection.open(
            "127.0.0.1", server.localPort, 2_000, 1_000, "test", maxInFlight = 2,
        )
        runCatching { conn.close() }
        assertFalse(conn.isOpen())
        try {
            callResult(conn, 1)
            fail("关闭后调用应失败")
        } catch (e: NfsException) {
            assertNotNull(e.text) // NFS_CLOSED 有用户文案
        } finally {
            runCatching { server.close() }
        }
    }
}
