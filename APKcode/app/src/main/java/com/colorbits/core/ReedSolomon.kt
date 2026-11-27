package com.colorbits.core

/**
 * Reed-Solomon sobre GF(256) (polinomio 0x11d, raíces α^0..α^(nsym-1)),
 * compatible con el codificador del HTML. Decodificación de errores con
 * Berlekamp-Massey + Chien + Forney.
 */
object ReedSolomon {
    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x; LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
    private fun div(a: Int, b: Int): Int {
        if (b == 0) throw ArithmeticException("div 0")
        return if (a == 0) 0 else EXP[(LOG[a] + 255 - LOG[b]) % 255]
    }
    private fun pow2(p: Int) = EXP[((p % 255) + 255) % 255]
    private fun inv(a: Int) = EXP[255 - LOG[a]]

    private fun polyScale(p: IntArray, x: Int) = IntArray(p.size) { mul(p[it], x) }
    private fun polyAdd(p: IntArray, q: IntArray): IntArray {
        val r = IntArray(maxOf(p.size, q.size))
        for (i in p.indices) r[i + r.size - p.size] = p[i]
        for (i in q.indices) r[i + r.size - q.size] = r[i + r.size - q.size] xor q[i]
        return r
    }
    private fun polyMul(p: IntArray, q: IntArray): IntArray {
        val r = IntArray(p.size + q.size - 1)
        for (j in q.indices) for (i in p.indices) r[i + j] = r[i + j] xor mul(p[i], q[j])
        return r
    }
    private fun polyEval(p: IntArray, x: Int): Int {
        var y = p[0]
        for (i in 1 until p.size) y = mul(y, x) xor p[i]
        return y
    }

    private val genCache = HashMap<Int, IntArray>()
    private fun generator(nsym: Int): IntArray = synchronized(genCache) {
        genCache.getOrPut(nsym) {
            var g = intArrayOf(1)
            for (i in 0 until nsym) g = polyMul(g, intArrayOf(1, pow2(i)))
            g
        }
    }

    /** Paridad (usado en pruebas). */
    fun parity(msg: IntArray, nsym: Int): IntArray {
        val gen = generator(nsym)
        val buf = IntArray(msg.size + nsym)
        System.arraycopy(msg, 0, buf, 0, msg.size)
        for (i in msg.indices) {
            val c = buf[i]
            if (c != 0) for (j in 1 until gen.size) buf[i + j] = buf[i + j] xor mul(gen[j], c)
        }
        return buf.copyOfRange(msg.size, buf.size)
    }

    class Result(val data: IntArray, val corrected: Int)

    /** Corrige la palabra código completa (datos+paridad). Devuelve null si no es corregible. */
    fun decode(cw: IntArray, nsym: Int): Result? {
        try {
            val synd = IntArray(nsym + 1)
            var any = false
            for (i in 0 until nsym) { synd[i + 1] = polyEval(cw, pow2(i)); if (synd[i + 1] != 0) any = true }
            if (!any) return Result(cw.copyOfRange(0, cw.size - nsym), 0)

            // Berlekamp-Massey
            var errLoc = intArrayOf(1)
            var oldLoc = intArrayOf(1)
            val shift = synd.size - nsym
            for (i in 0 until nsym) {
                val k = i + shift
                var delta = synd[k]
                for (j in 1 until errLoc.size) delta = delta xor mul(errLoc[errLoc.size - 1 - j], synd[k - j])
                oldLoc = oldLoc + 0
                if (delta != 0) {
                    if (oldLoc.size > errLoc.size) {
                        val newLoc = polyScale(oldLoc, delta)
                        oldLoc = polyScale(errLoc, inv(delta))
                        errLoc = newLoc
                    }
                    errLoc = polyAdd(errLoc, polyScale(oldLoc, delta))
                }
            }
            var lead = 0
            while (lead < errLoc.size - 1 && errLoc[lead] == 0) lead++
            errLoc = errLoc.copyOfRange(lead, errLoc.size)
            val errs = errLoc.size - 1
            if (errs * 2 > nsym || errs == 0) return null

            // Chien
            val rev = errLoc.reversedArray()
            val n = cw.size
            val errPos = ArrayList<Int>()
            for (i in 0 until n) if (polyEval(rev, pow2(i)) == 0) errPos.add(n - 1 - i)
            if (errPos.size != errs) return null

            // Forney
            val coefPos = IntArray(errPos.size) { n - 1 - errPos[it] }
            var eLoc = intArrayOf(1)
            for (p in coefPos) eLoc = polyMul(eLoc, polyAdd(intArrayOf(1), intArrayOf(pow2(p), 0)))
            val prod = polyMul(synd.reversedArray(), eLoc)
            val errEval = prod.copyOfRange(prod.size - eLoc.size, prod.size).reversedArray()
            val evalRev = errEval.reversedArray()
            val x = IntArray(coefPos.size) { pow2(-(255 - coefPos[it])) }
            val out = cw.copyOf()
            for (i in x.indices) {
                val xiInv = inv(x[i])
                var prime = 1
                for (j in x.indices) if (j != i) prime = mul(prime, 1 xor mul(xiInv, x[j]))
                if (prime == 0) return null
                val y = mul(x[i], polyEval(evalRev, xiInv))
                out[errPos[i]] = out[errPos[i]] xor div(y, prime)
            }
            for (i in 0 until nsym) if (polyEval(out, pow2(i)) != 0) return null
            return Result(out.copyOfRange(0, n - nsym), errs)
        } catch (e: ArithmeticException) {
            return null
        }
    }
}
