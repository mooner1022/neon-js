package dev.mooner.neonwasm.unkernel

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The guest's network, in user mode: a port of the stack of unkernel's JavaScript host (js/core/net.ts, NetStack and
 * TcpConn, with the sockets of its `directBackend`). The guest's driver (kwnet) hands Ethernet frames to [send] and
 * takes those given to [output]. Behind it is one network, 10.0.2.0/24:
 *
 * - **DHCP** gives the guest 10.0.2.15, the gateway 10.0.2.2 and the name server 10.0.2.3.
 * - **DNS** queries to the name server are answered here, from the host's resolver (A records only).
 * - **TCP** connections the guest opens are ended here, and each is a socket of the host's: this is the other end of
 *   the guest's TCP (sequence numbers, windows, retransmission), not a relay of its packets.
 * - **UDP** datagrams go out through a socket of the host's for each flow.
 * - **ICMP**: the gateway and the name server answer a ping; no other address does (no raw sockets).
 *
 * Nothing reaches the guest from outside, and the gateway is not the host's loopback: the guest reaches what the host
 * reaches by its routes (its LAN too), not 127.0.0.1.
 *
 * Everything the stack knows is touched by one thread ([loop]); sockets are read, written and connected on others
 * ([io]), which post what happened to it. No thread here touches the guest's memory.
 *
 * The stack this is a port of is part of unkernel's JavaScript SDK (https://github.com/pithings/unkernel, `js/`), which
 * is under the MIT license: Copyright (c) 2026 Pooya Parsa.
 */
internal class UserNet(private val log: (String) -> Unit, private val output: (ByteArray) -> Unit) {
    val mac = byteArrayOf(0x52, 0x54, 0x00, 0x12, 0x34, 0x56)
    private val gwMac = byteArrayOf(0x52, 0x55, 0x0a, 0x00, 0x02, 0x02)
    private var guestMac = mac.clone()
    private val net = ip4(10, 0, 2, 0)
    private val mask = ip4(255, 255, 255, 0)
    private val gw = ip4(10, 0, 2, 2)
    private val dns = ip4(10, 0, 2, 3)
    private val guest = ip4(10, 0, 2, 15)

    private val loop = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "unkernel-net").apply { isDaemon = true } }
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "unkernel-net-io").apply { isDaemon = true } }
    private val tcp = HashMap<Long, TcpConn>()
    private val udp = LinkedHashMap<Long, UdpFlow>()
    private var ipId = 1

    val framesFromGuest = AtomicLong()
    val framesToGuest = AtomicLong()
    val tcpOpened = AtomicLong()
    val udpOpened = AtomicLong()
    val dnsQueries = AtomicLong()
    val bytesFromHost = AtomicLong()
    val bytesToHost = AtomicLong()

    init {
        loop.scheduleAtFixedRate({ udpExpire() }, UDP_IDLE_MS / 4, UDP_IDLE_MS / 4, TimeUnit.MILLISECONDS)
    }

    /** A frame the guest sent (the caller's copy: it is kept). */
    fun send(frame: ByteArray) {
        framesFromGuest.incrementAndGet()
        post { input(frame) }
    }

    fun close() {
        loop.shutdownNow()
        io.shutdownNow()
        for (c in tcp.values.toList()) c.handle?.destroy()
        for (f in udp.values.toList()) f.close()
    }

    private fun post(what: () -> Unit) {
        try {
            loop.execute {
                try {
                    what()
                } catch (e: Exception) {
                    log("[net] $e")
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // (closed)
        }
    }

    private fun emit(frame: ByteArray) {
        framesToGuest.incrementAndGet()
        output(frame)
    }

    /** The host's address for the guest's [ip], or null for one that is not outside (the network's own, loopback, multicast). */
    private fun backendHost(ip: Int): InetAddress? {
        if (ip == gw || (ip and mask) == net) return null
        if (ip == -1 || ip ushr 28 == 14 || ip ushr 24 == 0 || ip ushr 24 == 127) return null
        return InetAddress.getByAddress(byteArrayOf((ip ushr 24).toByte(), (ip ushr 16).toByte(), (ip ushr 8).toByte(), ip.toByte()))
    }

    private fun input(f: ByteArray) {
        if (f.size < 14) return
        when (u16(f, 12)) {
            ETH_ARP -> arp(f)
            ETH_IP -> ipv4(f)
        }
    }

    /** Every address of the network but the guest's is the gateway's interface. */
    private fun arp(f: ByteArray) {
        if (f.size < 42 || u16(f, 20) != 1) return
        val tip = u32(f, 38)
        val sip = u32(f, 28)
        if (tip == sip || tip == guest || (tip and mask) != net) return
        guestMac = f.copyOfRange(22, 28)
        val r = ByteArray(42)
        guestMac.copyInto(r, 0)
        gwMac.copyInto(r, 6)
        put16(r, 12, ETH_ARP)
        put16(r, 14, 1)
        put16(r, 16, ETH_IP)
        r[18] = 6
        r[19] = 4
        put16(r, 20, 2)
        gwMac.copyInto(r, 22)
        put32(r, 28, tip)
        f.copyInto(r, 32, 22, 28)
        put32(r, 38, sip)
        emit(r)
    }

    private fun ipv4(f: ByteArray) {
        if (f.size < 34 || u8(f, 14) shr 4 != 4) return
        val ihl = (u8(f, 14) and 15) * 4
        val total = u16(f, 16)
        val proto = u8(f, 23)
        val src = u32(f, 26)
        val dst = u32(f, 30)
        val l4 = 14 + ihl
        val end = minOf(f.size, if (total != 0) 14 + total else f.size)
        if (ihl < 20 || end < l4) return
        if (u16(f, 20) and 0x3FFF != 0) return // (a fragment)
        guestMac = f.copyOfRange(6, 12)
        when (proto) {
            PROTO_TCP -> tcpInput(f, dst, l4, end)
            PROTO_UDP -> udpInput(f, src, dst, l4, end)
            PROTO_ICMP -> icmpInput(f, src, dst, l4, end)
        }
    }

    /** A frame to the guest with an IPv4 header from [src] to [dst] and room for [l4len] bytes after it (at 34). */
    private fun ipFrame(src: Int, dst: Int, proto: Int, l4len: Int, dstMac: ByteArray = guestMac): ByteArray {
        val f = ByteArray(34 + l4len)
        dstMac.copyInto(f, 0)
        gwMac.copyInto(f, 6)
        f[12] = 8
        f[14] = 0x45
        put16(f, 16, 20 + l4len)
        ipId = (ipId + 1) and 0xFFFF
        put16(f, 18, ipId)
        put16(f, 20, 0x4000)
        f[22] = 64
        f[23] = proto.toByte()
        put32(f, 26, src)
        put32(f, 30, dst)
        put16(f, 24, fold(sum16(f, 14, 20, 0)))
        return f
    }

    private fun l4csum(f: ByteArray, src: Int, dst: Int, proto: Int, off: Int, len: Int): Int =
        fold(sum16(f, off, len, (src ushr 16).toLong() + (src and 0xFFFF) + (dst ushr 16) + (dst and 0xFFFF) + proto + len))

    // ------------------------------------------------------------------ ICMP

    private fun icmpInput(f: ByteArray, src: Int, dst: Int, l4: Int, end: Int) {
        if (u8(f, l4) != 8 || end - l4 < 8) return
        if (dst == gw || dst == dns) {
            val len = end - l4
            val r = ipFrame(dst, src, PROTO_ICMP, len)
            f.copyInto(r, 34, l4, end)
            r[34] = 0
            put16(r, 36, 0)
            put16(r, 36, fold(sum16(r, 34, len, 0)))
            emit(r)
        } else if (backendHost(dst) != null) {
            icmpUnreachable(f.copyOfRange(14, minOf(end, l4 + 8)), src, gw, 13) // (no ping from here: prohibited)
        }
    }

    private fun icmpUnreachable(quote: ByteArray, to: Int, from: Int, code: Int) {
        val r = ipFrame(from, to, PROTO_ICMP, 8 + quote.size)
        r[34] = 3
        r[35] = code.toByte()
        quote.copyInto(r, 42)
        put16(r, 36, fold(sum16(r, 34, 8 + quote.size, 0)))
        emit(r)
    }

    // ------------------------------------------------------------------ UDP, DHCP, DNS

    private fun sendUdp(src: Int, sport: Int, dst: Int, dport: Int, payload: ByteArray, dstMac: ByteArray = guestMac) {
        val f = ipFrame(src, dst, PROTO_UDP, 8 + payload.size, dstMac)
        put16(f, 34, sport)
        put16(f, 36, dport)
        put16(f, 38, 8 + payload.size)
        payload.copyInto(f, 42)
        val sum = l4csum(f, src, dst, PROTO_UDP, 34, 8 + payload.size)
        put16(f, 40, if (sum == 0) 0xFFFF else sum)
        emit(f)
    }

    private fun udpInput(f: ByteArray, src: Int, dst: Int, l4: Int, end: Int) {
        if (end - l4 < 8) return
        val sport = u16(f, l4)
        val dport = u16(f, l4 + 2)
        val pend = minOf(end, l4 + u16(f, l4 + 4))
        if (pend < l4 + 8) return
        val payload = f.copyOfRange(l4 + 8, pend)
        if (dport == 67) return dhcp(payload)
        if (dport == 53 && (dst == dns || dst == gw)) return dnsQuery(payload, src, sport, dst)
        if (dst == -1 || dst ushr 28 == 14) return
        val quote = f.copyOfRange(14, l4 + 8)
        val host = backendHost(dst) ?: return icmpUnreachable(quote, src, dst, 3)
        val key = key(sport, dst, dport)
        val flow = udp.remove(key) ?: udpOpen(key, sport, dst, dport, host) ?: return
        udp[key] = flow // (the most recently used last)
        flow.lastActive = System.nanoTime()
        flow.send(payload)
    }

    private inner class UdpFlow(val key: Long, val gport: Int, val ip: Int, val port: Int, val sock: DatagramSocket) {
        var lastActive = System.nanoTime()
        @Volatile var closed = false

        fun start() {
            io.execute {
                val buf = ByteArray(65536)
                val p = DatagramPacket(buf, buf.size)
                try {
                    while (!closed) {
                        sock.receive(p)
                        val d = buf.copyOf(p.length)
                        post {
                            if (!closed) {
                                lastActive = System.nanoTime()
                                bytesFromHost.addAndGet(d.size.toLong())
                                sendUdp(ip, port, guest, gport, d)
                            }
                        }
                    }
                } catch (e: Exception) {
                    post { udpClose(this) }
                }
            }
        }

        fun send(d: ByteArray) {
            try {
                sock.send(DatagramPacket(d, d.size))
                bytesToHost.addAndGet(d.size.toLong())
            } catch (e: Exception) {
                udpClose(this)
            }
        }

        fun close() {
            closed = true
            sock.close()
        }
    }

    private fun udpOpen(key: Long, gport: Int, ip: Int, port: Int, host: InetAddress): UdpFlow? {
        if (udp.size >= UDP_MAX_FLOWS) udpClose(udp.values.first())
        val sock = try {
            DatagramSocket().apply { connect(host, port) }
        } catch (e: Exception) {
            log("[net] udp ${ip4str(ip)}:$port: $e")
            return null
        }
        udpOpened.incrementAndGet()
        return UdpFlow(key, gport, ip, port, sock).also { it.start() }
    }

    private fun udpClose(f: UdpFlow) {
        if (udp[f.key] === f) udp.remove(f.key)
        f.close()
    }

    private fun udpExpire() {
        val old = System.nanoTime() - UDP_IDLE_MS * 1_000_000
        for (f in udp.values.toList()) if (f.lastActive < old) udpClose(f)
    }

    /** DISCOVER and REQUEST get the one lease; INFORM its options. */
    private fun dhcp(p: ByteArray) {
        if (p.size < 240 || u8(p, 0) != 1 || u32(p, 236) != 0x63825363) return
        var type = 0
        var i = 240
        while (i < p.size && u8(p, i) != 255) {
            if (u8(p, i) == 0) {
                i++
                continue
            }
            if (i + 1 >= p.size) break
            if (u8(p, i) == 53 && i + 2 < p.size) type = u8(p, i + 2)
            i += 2 + u8(p, i + 1)
        }
        val reply = when (type) {
            1 -> 2
            3, 8 -> 5
            else -> return
        }
        val o = java.io.ByteArrayOutputStream()
        fun opt(code: Int, vararg v: Int) {
            o.write(code)
            o.write(v.size)
            for (x in v) o.write(x)
        }
        fun bytes4(n: Int) = intArrayOf(n ushr 24, n ushr 16 and 255, n ushr 8 and 255, n and 255)
        opt(53, reply)
        opt(54, *bytes4(gw))
        if (type != 8) opt(51, *bytes4(86400))
        opt(1, *bytes4(mask))
        opt(3, *bytes4(gw))
        opt(6, *bytes4(dns))
        opt(28, *bytes4(net or mask.inv()))
        o.write(255)
        val opts = o.toByteArray()
        val r = ByteArray(240 + opts.size)
        r[0] = 2
        r[1] = 1
        r[2] = 6
        p.copyInto(r, 4, 4, 8)
        p.copyInto(r, 10, 10, 12)
        p.copyInto(r, 12, 12, 16)
        if (type != 8) put32(r, 16, guest)
        put32(r, 20, gw)
        p.copyInto(r, 28, 28, 44)
        put32(r, 236, 0x63825363)
        opts.copyInto(r, 240)
        sendUdp(gw, 67, -1, 68, r, ByteArray(6) { -1 })
        if (reply == 5) guestMac = p.copyOfRange(28, 34)
    }

    /** One question for an A record is answered from the host's resolver; any other type has no answer. */
    private fun dnsQuery(q: ByteArray, src: Int, sport: Int, dst: Int) {
        if (q.size < 12 || u8(q, 2) and 0x80 != 0 || u16(q, 4) != 1) return
        val labels = ArrayList<String>()
        var i = 12
        while (i < q.size && u8(q, i) != 0) {
            val n = u8(q, i)
            if (n and 0xC0 != 0 || i + 1 + n > q.size) return
            labels.add(String(q, i + 1, n, Charsets.ISO_8859_1))
            i += 1 + n
        }
        if (i + 5 > q.size) return
        val qtype = u16(q, i + 1)
        val qclass = u16(q, i + 3)
        val qend = i + 5
        val name = labels.joinToString(".")
        dnsQueries.incrementAndGet()
        fun answer(rcode: Int, addrs: List<ByteArray>) {
            val r = ByteArray(qend + addrs.size * 16)
            q.copyInto(r, 0, 0, qend)
            put16(r, 2, ((u8(q, 2) and 1) shl 8) or 0x8080 or rcode)
            put16(r, 6, addrs.size)
            put16(r, 8, 0)
            put16(r, 10, 0)
            var o = qend
            for (a in addrs) {
                put16(r, o, 0xC00C)
                put16(r, o + 2, 1)
                put16(r, o + 4, 1)
                put32(r, o + 6, 60)
                put16(r, o + 10, 4)
                a.copyInto(r, o + 12)
                o += 16
            }
            sendUdp(dst, 53, src, sport, r)
        }
        if (qtype != 1 || qclass != 1) return answer(0, emptyList())
        io.execute {
            var rcode = 0
            var addrs = emptyList<ByteArray>()
            try {
                addrs = InetAddress.getAllByName(name).filterIsInstance<Inet4Address>().map { it.address }
                if (addrs.isEmpty()) rcode = 3
            } catch (e: UnknownHostException) {
                rcode = 3
            } catch (e: Exception) {
                rcode = 2
                log("[net] dns $name: $e")
            }
            post { answer(rcode, addrs) }
        }
    }

    // ------------------------------------------------------------------ TCP

    private fun sendTcp(ip: Int, port: Int, gport: Int, flags: Int, seq: Int, ack: Int, wnd: Int, opts: ByteArray?, from: ByteQueue?, fromOff: Int, payloadLen: Int) {
        val hl = 20 + (opts?.size ?: 0)
        val f = ipFrame(ip, guest, PROTO_TCP, hl + payloadLen)
        put16(f, 34, port)
        put16(f, 36, gport)
        put32(f, 38, seq)
        put32(f, 42, if (flags and ACK != 0) ack else 0)
        f[46] = ((hl / 4) shl 4).toByte()
        f[47] = flags.toByte()
        put16(f, 48, wnd)
        opts?.copyInto(f, 54)
        if (payloadLen != 0) from!!.copyTo(f, 34 + hl, fromOff, payloadLen)
        put16(f, 50, l4csum(f, ip, guest, PROTO_TCP, 34, hl + payloadLen))
        emit(f)
    }

    private fun tcpInput(f: ByteArray, dst: Int, l4: Int, end: Int) {
        if (end - l4 < 20) return
        val hl = (u8(f, l4 + 12) shr 4) * 4
        if (hl < 20 || l4 + hl > end) return
        val sport = u16(f, l4)
        val dport = u16(f, l4 + 2)
        val seq = u32(f, l4 + 4)
        val ack = u32(f, l4 + 8)
        val flags = u8(f, l4 + 13)
        val win = u16(f, l4 + 14)
        val payload = f.copyOfRange(l4 + hl, end)
        val key = key(sport, dst, dport)
        var c = tcp[key]
        if (flags and (SYN or ACK) == SYN) {
            if (c != null && c.irs == seq) return c.input(seq, ack, flags, win, payload)
            c?.close()
            var mss: Int? = null
            var wscale: Int? = null
            var i = l4 + 20
            while (i < l4 + hl) {
                val kind = u8(f, i)
                if (kind == 0) break
                if (kind == 1) {
                    i++
                    continue
                }
                if (i + 1 >= l4 + hl) break
                if (kind == 2 && i + 3 < l4 + hl) mss = u16(f, i + 2)
                if (kind == 3 && i + 2 < l4 + hl) wscale = minOf(u8(f, i + 2), 14)
                i += maxOf(2, u8(f, i + 1))
            }
            c = TcpConn(key, sport, dst, dport, seq, mss, wscale, win)
            tcp[key] = c
            tcpOpened.incrementAndGet()
            c.connect()
            return
        }
        if (c != null) return c.input(seq, ack, flags, win, payload)
        if (flags and RST != 0) return
        // (no such connection: a reset)
        if (flags and ACK != 0) sendTcp(dst, dport, sport, RST, ack, 0, 0, null, null, 0, 0)
        else sendTcp(dst, dport, sport, RST or ACK, 0, seq + payload.size + (if (flags and FIN != 0) 1 else 0), 0, null, null, 0, 0)
    }

    /** A host socket for a connection: read, written and connected on threads of its own. */
    private inner class Handle(val conn: TcpConn, val host: InetAddress, val port: Int) {
        val socket = Socket()
        val buffered = AtomicInteger()
        private val writes = LinkedBlockingQueue<ByteArray>()
        private val pauseLock = Object()
        private var paused = false
        @Volatile var destroyed = false

        fun start() {
            io.execute {
                try {
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                } catch (e: Exception) {
                    if (!destroyed) post { conn.onClose(e) }
                    return@execute
                }
                post { conn.onConnect() }
                io.execute { writer() }
                try {
                    val inp = socket.getInputStream()
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        val d = buf.copyOf(n)
                        bytesFromHost.addAndGet(n.toLong())
                        // (handed over before the next read, so that the connection can pause this one)
                        loop.submit { conn.onData(d) }.get()
                        synchronized(pauseLock) { while (paused && !destroyed) pauseLock.wait() }
                    }
                    if (!destroyed) post { conn.onEnd() }
                } catch (e: Exception) {
                    if (!destroyed) post { conn.onClose(e) }
                }
            }
        }

        private fun writer() {
            try {
                val out = socket.getOutputStream()
                while (true) {
                    val d = writes.take()
                    if (d === END) {
                        socket.shutdownOutput()
                        return
                    }
                    out.write(d)
                    bytesToHost.addAndGet(d.size.toLong())
                    if (buffered.addAndGet(-d.size) == 0) post { conn.onDrain() }
                }
            } catch (e: Exception) {
                if (!destroyed) post { conn.onClose(e) }
            }
        }

        fun write(d: ByteArray) {
            buffered.addAndGet(d.size)
            writes.add(d)
        }

        fun end() {
            writes.add(END)
        }

        fun pause() {
            synchronized(pauseLock) { paused = true }
        }

        fun resume() {
            synchronized(pauseLock) {
                paused = false
                pauseLock.notifyAll()
            }
        }

        fun destroy() {
            destroyed = true
            try {
                socket.close()
            } catch (e: Exception) {
            }
            writes.add(END)
            resume()
        }
    }

    /** The other end of a connection of the guest's (unkernel's TcpConn). Sequence numbers are Ints that wrap. */
    private inner class TcpConn(val key: Long, val gport: Int, val ip: Int, val port: Int, seq: Int, mssOpt: Int?, wscaleOpt: Int?, win: Int) {
        val irs = seq
        var rcvNxt = seq + 1
        val iss = ThreadLocalRandom.current().nextInt()
        var sndUna = iss
        var sndNxt = iss
        val mss = mssOpt ?: 536
        val sndWscale = wscaleOpt ?: 0
        val rcvWscale = if (wscaleOpt != null) 4 else 0
        /** The end of the guest's window: what it has room for. */
        var sndWl = iss + 1 + win
        val sendq = ByteQueue()
        var state = CONNECTING
        var remoteEof = false
        var finSent = false
        var guestFin = false
        var paused = false
        var rto = RTO_MS
        var retries = 0
        var timer: ScheduledFuture<*>? = null
        var lastWnd = 0
        var handle: Handle? = null

        fun rcvWnd(): Int = minOf(maxOf(0, RCVBUF - (handle?.buffered?.get() ?: 0)) shr rcvWscale, 65535)

        fun send(flags: Int, seq: Int, payloadLen: Int = 0, opts: ByteArray? = null) {
            val wnd = rcvWnd()
            lastWnd = wnd shl rcvWscale
            sendTcp(ip, port, gport, flags, seq, rcvNxt, wnd, opts, sendq, seq - sndUna, payloadLen)
        }

        fun ack() = send(ACK, sndNxt)

        fun synAck() {
            var o = byteArrayOf(2, 4, 5, 180.toByte()) // MSS 1460
            if (sndWscale != 0 || rcvWscale != 0) o += byteArrayOf(1, 3, 3, rcvWscale.toByte())
            send(SYN or ACK, iss, 0, o)
            sndNxt = iss + 1
            armTimer()
        }

        fun flush() {
            if (state != ESTABLISHED) return
            var sent = false
            while (true) {
                val off = sndNxt - sndUna
                val unsent = sendq.length - off
                val room = sndWl - sndNxt
                if (unsent <= 0 || room <= 0) break
                val n = minOf(unsent, room, mss)
                send(ACK or PSH, sndNxt, n)
                sndNxt += n
                sent = true
            }
            if (remoteEof && !finSent && sndNxt - sndUna == sendq.length) {
                send(FIN or ACK, sndNxt)
                sndNxt += 1
                finSent = true
                sent = true
            }
            if (sent || sendq.length != 0 && sndWl - sndNxt <= 0) armTimer()
            if (paused && sendq.length < SNDBUF_HIGH / 2) {
                paused = false
                handle?.resume()
            }
        }

        fun armTimer() {
            if (timer != null) return
            timer = loop.schedule({
                try {
                    onTimer()
                } catch (e: Exception) {
                    log("[net] $e")
                }
            }, rto, TimeUnit.MILLISECONDS)
        }

        fun clearTimer() {
            timer?.cancel(false)
            timer = null
        }

        fun onTimer() {
            timer = null
            if (state == CLOSED) return
            if (++retries > MAX_RETRIES) {
                log("[net] tcp ${ip4str(ip)}:$port: guest unresponsive, resetting")
                send(RST or ACK, sndNxt)
                close()
                return
            }
            rto = minOf(rto * 2, RTO_MAX_MS)
            if (state == SYNRCVD) {
                sndNxt = iss
                synAck()
            } else if (sndNxt - sndUna > 0) {
                sndNxt = sndUna
                finSent = false
                flush()
            } else if (sendq.length != 0) {
                send(ACK, sndUna - 1) // (a window probe)
                armTimer()
            }
        }

        fun connect() {
            val host = backendHost(ip) ?: return refuse(null)
            handle = Handle(this, host, port).also { it.start() }
        }

        fun onConnect() {
            if (state != CONNECTING) return
            state = SYNRCVD
            synAck()
        }

        fun onData(d: ByteArray) {
            if (state == CLOSED) return
            sendq.push(d)
            if (!paused && sendq.length >= SNDBUF_HIGH) {
                paused = true
                handle?.pause()
            }
            flush()
        }

        fun onEnd() {
            if (state == CLOSED) return
            remoteEof = true
            flush()
        }

        fun onDrain() {
            if (state == ESTABLISHED && lastWnd < RCVBUF / 2) ack()
        }

        fun onClose(err: Exception) {
            if (state == CLOSED) return
            if (state == CONNECTING) return refuse(err)
            log("[net] tcp ${ip4str(ip)}:$port: $err")
            send(RST or ACK, sndNxt)
            close()
        }

        fun refuse(err: Exception?) {
            if (err != null) log("[net] tcp connect ${ip4str(ip)}:$port: $err")
            sendTcp(ip, port, gport, RST or ACK, 0, rcvNxt, 0, null, null, 0, 0)
            close()
        }

        fun close() {
            if (state == CLOSED) return
            state = CLOSED
            clearTimer()
            if (tcp[key] === this) tcp.remove(key)
            handle?.destroy()
        }

        fun maybeDone() {
            if (guestFin && finSent && sndUna == sndNxt) close()
        }

        fun input(seq0: Int, ackNo: Int, flags: Int, win: Int, payload: ByteArray) {
            if (flags and RST != 0) return close()
            if (flags and SYN != 0) {
                if (state == SYNRCVD) {
                    sndNxt = iss
                    clearTimer()
                    synAck()
                }
                return
            }
            if (flags and ACK == 0 || state == CONNECTING) return
            if (sndUna - ackNo < 0 && ackNo - sndNxt <= 0) {
                var n = ackNo - sndUna
                if (state == SYNRCVD) {
                    state = ESTABLISHED
                    n--
                }
                if (finSent && ackNo == sndNxt) n--
                if (n > 0) sendq.drop(n)
                sndUna = ackNo
                retries = 0
                rto = RTO_MS
                clearTimer()
                if (sndUna != sndNxt) armTimer()
            }
            if (state == SYNRCVD) return
            if (sndUna - ackNo <= 0) sndWl = ackNo + (win shl sndWscale)
            if (sndUna == sndNxt) retries = 0
            val len = payload.size
            var data = payload
            var needAck = false
            val fin = flags and FIN != 0
            if (len != 0 || fin) {
                val skip = rcvNxt - seq0
                if (skip > 0) {
                    if (skip >= len + (if (fin) 1 else 0)) return ack()
                    data = data.copyOfRange(minOf(skip, len), len)
                } else if (skip < 0) return ack() // (out of order: the guest sends it again)
                if (data.isNotEmpty() && !guestFin) {
                    handle?.write(data)
                    rcvNxt += data.size
                }
                if (fin && !guestFin) {
                    guestFin = true
                    rcvNxt += 1
                    handle?.end()
                }
                needAck = true
            }
            val before = sndNxt
            flush()
            if (needAck && sndNxt == before) ack()
            maybeDone()
        }
    }

    /** Bytes in the order they came, read at an offset from the first not yet dropped. */
    private class ByteQueue {
        private val chunks = ArrayDeque<ByteArray>()
        private var head = 0
        var length = 0
            private set

        fun push(b: ByteArray) {
            if (b.isEmpty()) return
            chunks.addLast(b)
            length += b.size
        }

        fun drop(count: Int) {
            var n = minOf(count, length)
            length -= n
            while (n > 0) {
                val avail = chunks.first().size - head
                if (n < avail) {
                    head += n
                    return
                }
                n -= avail
                chunks.removeFirst()
                head = 0
            }
        }

        fun copyTo(dst: ByteArray, dstOff: Int, offset: Int, len: Int) {
            var pos = head + offset
            var at = dstOff
            var left = len
            for (c in chunks) {
                if (pos >= c.size) {
                    pos -= c.size
                    continue
                }
                val take = minOf(left, c.size - pos)
                c.copyInto(dst, at, pos, pos + take)
                at += take
                left -= take
                pos = 0
                if (left == 0) return
            }
            throw IllegalStateException("net: $left bytes past the queue")
        }
    }

    private companion object {
        const val ETH_ARP = 0x0806
        const val ETH_IP = 0x0800
        const val PROTO_ICMP = 1
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17
        const val FIN = 1
        const val SYN = 2
        const val RST = 4
        const val PSH = 8
        const val ACK = 16
        const val CONNECTING = 0
        const val SYNRCVD = 1
        const val ESTABLISHED = 2
        const val CLOSED = 3
        const val RCVBUF = 262144
        const val SNDBUF_HIGH = 524288
        const val RTO_MS = 1000L
        const val RTO_MAX_MS = 8000L
        const val MAX_RETRIES = 8
        const val UDP_IDLE_MS = 60_000L
        const val UDP_MAX_FLOWS = 256
        const val CONNECT_TIMEOUT_MS = 20_000
        val END = ByteArray(0)

        fun ip4(a: Int, b: Int, c: Int, d: Int): Int = (a shl 24) or (b shl 16) or (c shl 8) or d
        fun ip4str(n: Int): String = "${n ushr 24}.${n ushr 16 and 255}.${n ushr 8 and 255}.${n and 255}"
        fun key(gport: Int, ip: Int, port: Int): Long = (gport.toLong() shl 48) or ((ip.toLong() and 0xFFFFFFFFL) shl 16) or port.toLong()
        fun u8(f: ByteArray, i: Int): Int = f[i].toInt() and 0xFF
        fun u16(f: ByteArray, i: Int): Int = (u8(f, i) shl 8) or u8(f, i + 1)
        fun u32(f: ByteArray, i: Int): Int = (u16(f, i) shl 16) or u16(f, i + 2)
        fun put16(f: ByteArray, i: Int, v: Int) {
            f[i] = (v ushr 8).toByte()
            f[i + 1] = v.toByte()
        }
        fun put32(f: ByteArray, i: Int, v: Int) {
            put16(f, i, v ushr 16)
            put16(f, i + 2, v)
        }
        fun sum16(f: ByteArray, off: Int, len: Int, start: Long): Long {
            var s = start
            val end = off + len
            var i = off
            while (i + 1 < end) {
                s += u16(f, i)
                i += 2
            }
            if (i < end) s += u8(f, i) shl 8
            return s
        }
        fun fold(sum: Long): Int {
            var s = sum
            while (s > 0xFFFF) s = (s and 0xFFFF) + (s ushr 16)
            return s.toInt().inv() and 0xFFFF
        }
    }
}
