package host.vorv.healer

import android.util.Log
import host.vorv.tools.Attempt
import host.vorv.watchdog.PatchDexLoader
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.jar.JarFile

/**
 * PatchVerifier — the COMPLETENESS gate (v0.6.8; user requirement: "when it
 * self-fixes, the fix must be complete and correct — no partial fixes").
 *
 * A patch that compiles is NOT a complete fix: the model may have dropped a
 * method, renamed a parameter default, forgotten the dispatch interface, or
 * returned the original class unchanged. Before a patch is signed or shown
 * to the user, it is loaded in an ISOLATED classloader (its own dex, the app
 * classes on the parent path) and compared against the ORIGINAL running class:
 *
 *   1. every PUBLIC constructor of the original must exist with a
 *      compatible parameter list in the patch;
 *   2. every PUBLIC method (including statics, and interface methods the
 *      original inherits from its dispatch base) must exist;
 *   3. every PUBLIC field must survive;
 *   4. the class must implement its PATCH-DISPATCH interface
 *      ([host.vorv.watchdog.PatchRegistry.dispatchBaseFor]) — the exact
 *      requirement for the patch to ever RUN;
 *   5. the class must be concrete and instantiable (not abstract);
 *   6. the patched class's method/constructor CODE must differ from the
 *      running original's bytecode — a same-body rewrite changes nothing and
 *      is rejected instead of reporting "verified".
 *
 * Failures return the exact list of omissions, which the heal loop feeds
 * back into the regeneration prompt. Nothing partial ever reaches the
 * signing step or the user.
 *
 * ON JVM vs ART: this verifier runs identically on-device (ART) and in
 * Robolectric tests (JVM) — it only needs Class objects and a classloader
 * that can see the patch dex plus the app classes.
 */
object PatchVerifier {

    private const val TAG = "Vorv/PatchVerifier"

    data class Verification(
        val ok: Boolean,
        val missingConstructors: List<String>,
        val missingMethods: List<String>,
        val missingFields: List<String>,
        val problems: List<String>,
        /** True when the loaded class is really the patch's, not the running original. */
        val shadowsOriginal: Boolean = false,
        /** True when the patch's method/constructor bytecode differs from the original's. */
        val bodyChanged: Boolean = false,
    ) {
        fun asFeedback(): String = buildString {
            if (ok) return@buildString
            appendLine("Your patch is INCOMPLETE — it was rejected by the completeness check.")
            if (missingConstructors.isNotEmpty()) {
                appendLine("Missing constructors:")
                missingConstructors.forEach { appendLine("  - $it") }
            }
            if (missingMethods.isNotEmpty()) {
                appendLine("Missing methods:")
                missingMethods.forEach { appendLine("  - $it") }
            }
            if (missingFields.isNotEmpty()) {
                appendLine("Missing public fields:")
                missingFields.forEach { appendLine("  - $it") }
            }
            problems.forEach { appendLine("Problem: $it") }
            appendLine(
                "Regenerate the COMPLETE class, keeping every public member of the " +
                    "original and changing the method bodies that fix the problem.",
            )
        }
    }

    /**
     * Verify [patchDex] against [originalClass]. The patch class must be the
     * same FQCN as [originalClass].
     *
     * The dex is loaded through [PatchDexLoader], which returns the PATCH's
     * class for that FQCN instead of the running app's. A parent-first loader
     * silently returned the original class, so every patch "passed" while
     * nothing had been checked (review C-1).
     *
     * @param appClasspath the running app's classes (jar/dir). Used to read the
     *   original `.class` bytes for the body comparison.
     * @param optimizedDir writable scratch directory for the dex loader.
     * @param patchedClassBytes the compiled patch's `.class` bytes, captured
     *   before the compiler work directory is deleted. When null, the verifier
     *   tries the loaded class's code source or loader URLs.
     */
    fun verify(
        patchDex: File,
        originalClass: Class<*>,
        appClasspath: List<File>,
        optimizedDir: File,
        patchedClassBytes: ByteArray? = null,
    ): Verification {
        if (!optimizedDir.exists() && !optimizedDir.mkdirs()) {
            return Verification(false, emptyList(), emptyList(), emptyList(),
                listOf("verifier scratch directory could not be created: ${optimizedDir.absolutePath}"))
        }
        val loader = try {
            PatchDexLoader(
                patchDex.absolutePath,
                optimizedDir.absolutePath,
                originalClass.classLoader ?: PatchVerifier::class.java.classLoader,
                setOf(originalClass.name),
            )
        } catch (e: Exception) {
            return Verification(false, emptyList(), emptyList(), emptyList(),
                listOf("patch dex could not be loaded: ${e.message}"))
        }
        return verifyWithLoader(loader, originalClass, appClasspath, patchedClassBytes)
    }

    /**
     * The comparison itself, against a loader the caller built. Split out so
     * tests can supply a JVM [java.net.URLClassLoader] and exercise the exact
     * production logic (review M-3).
     */
    fun verifyWithLoader(
        loader: ClassLoader,
        originalClass: Class<*>,
        appClasspath: List<File> = emptyList(),
        patchedClassBytes: ByteArray? = null,
    ): Verification {
        val fqcn = originalClass.name
        val missingCtors = mutableListOf<String>()
        val missingMethods = mutableListOf<String>()
        val missingFields = mutableListOf<String>()
        val problems = mutableListOf<String>()

        val patched: Class<*> = try {
            loader.loadClass(fqcn)
        } catch (e: ClassNotFoundException) {
            return Verification(false, emptyList(), emptyList(), emptyList(),
                listOf("patch dex does not contain $fqcn"), shadowsOriginal = false)
        } catch (e: LinkageError) {
            return Verification(false, emptyList(), emptyList(), emptyList(),
                listOf("patch dex does not contain $fqcn (${e.message})"), shadowsOriginal = false)
        }

        // The patch dex must have been used. A loader that returns the
        // running class proves the opposite, and the completeness diff below
        // would compare the original with itself and always pass.
        val shadows = patched !== originalClass &&
            patched.classLoader !== originalClass.classLoader
        if (!shadows) {
            problems.add("the loaded class is the running original — the patch dex was not used")
        }

        // 5. concrete + instantiable
        if (Modifier.isAbstract(patched.modifiers) || patched.isInterface) {
            problems.add("patch class is abstract or an interface — it must be concrete")
        }

        // 4. dispatch interface must be implemented by the PATCH class.
        val dispatchBase = host.vorv.watchdog.PatchRegistry.dispatchBaseFor(fqcn)
        if (dispatchBase != null && !dispatchBase.isAssignableFrom(patched)) {
            problems.add(
                "patch does not implement the dispatch interface ${dispatchBase.name} " +
                    "— it would never run; add it to the class declaration")
        }

        // #46: reading a class's own surface can throw NoClassDefFoundError
        // when a parameter or return type is missing from the loader. That is
        // a LinkageError, not an Exception, so it used to escape the heal
        // instead of reporting an incomplete verification.
        try {
            // 1. public constructors
            val originalCtors = originalClass.constructors
            val patchedCtorSigs = patched.constructors.map { it.signature() }.toSet()
            for (c in originalCtors) {
                if (c.signature() !in patchedCtorSigs) {
                    missingCtors.add("constructor ${c.signature()}")
                }
            }

            // 2. public methods (declared on the original; dispatch-interface
            //    methods are checked via requirement 4 anyway, but declared ones
            //    must all survive)
            val patchedMethodSigs = patched.methods.map { it.signature() }.toSet()
            for (m in originalClass.methods) {
                // Skip Object's own methods; every class has them.
                if (m.declaringClass == java.lang.Object::class.java) continue
                if (m.signature() !in patchedMethodSigs) {
                    missingMethods.add("method ${m.signature()}")
                }
            }

            // 3. public fields
            // L-4 (code review, 2026-11): fields are compared by NAME **AND
            // TYPE**. The old name-only set let a patch change a public field's
            // type (Long → String, Citation → String, …) and still pass — every
            // caller then broke at runtime (NoSuchFieldError / verify error on
            // first access) with the patch already signed and applied. A
            // type-changed field is now reported as an omission with the exact
            // expected and actual types, feeding the regeneration prompt.
            // A-50: static-ness is part of field linkage. A patch that turns a
            // public static field into an instance field of the same name and
            // type used to pass, then app code hit IncompatibleClassChangeError.
            val patchedFields = patched.fields.associate {
                it.name to (it.type to java.lang.reflect.Modifier.isStatic(it.modifiers))
            }
            for (f in originalClass.fields) {
                val found = patchedFields[f.name]
                if (found == null) {
                    missingFields.add("field ${f.type.simpleName} ${f.name}")
                } else {
                    val (patchedType, patchedStatic) = found
                    val originalStatic = java.lang.reflect.Modifier.isStatic(f.modifiers)
                    if (patchedType != f.type) {
                        missingFields.add(
                            "field ${f.name} changed type: ${f.type.name} → " +
                                "${patchedType.name} — keep the original type ${f.type.name}")
                    } else if (patchedStatic != originalStatic) {
                        missingFields.add(
                            "field ${f.name} changed ${if (originalStatic) "static" else "instance"} " +
                                "to ${if (patchedStatic) "static" else "instance"} — keep the original binding")
                    }
                }
            }
        } catch (e: LinkageError) {
            return Verification(false, emptyList(), emptyList(), emptyList(),
                listOf("the patch class surface could not be read: ${e.javaClass.simpleName}: ${e.message}"),
                shadowsOriginal = shadows)
        }

        // 6. body must actually differ from the running original. A rewrite
        // that reproduces the same constructor/method bytecode leaves the bug
        // in place; shape checks alone cannot tell that apart from a real fix.
        var bodyChanged = false
        if (shadows && missingCtors.isEmpty() && missingMethods.isEmpty() &&
            missingFields.isEmpty() && problems.isEmpty()
        ) {
            val classPath = fqcn.replace('.', '/') + ".class"
            val originalBytes = readOriginalClassBytes(originalClass, appClasspath, classPath)
            val patchedBytes = readPatchedClassBytes(patched, loader, classPath, patchedClassBytes)
            val originalBodies = originalBytes?.let { methodBodies(it) }
            val patchedBodies = patchedBytes?.let { methodBodies(it) }
            when {
                originalBodies == null -> problems.add(
                    "could not read the original class's method bodies — cannot prove the patch " +
                        "changes the running code")
                patchedBodies == null -> problems.add(
                    "could not read the patch class's method bodies — cannot prove the patch " +
                        "changes the running code")
                else -> {
                    val shared = originalBodies.keys.intersect(patchedBodies.keys)
                    val changed = shared.any { originalBodies[it] != patchedBodies[it] }
                    if (changed) {
                        bodyChanged = true
                    } else {
                        problems.add(
                            "patch class body is identical to the running original — no method or " +
                                "constructor body changed")
                    }
                }
            }
        }

        val ok = shadows && missingCtors.isEmpty() && missingMethods.isEmpty() &&
            missingFields.isEmpty() && problems.isEmpty() && bodyChanged
        if (!ok) {
            Log.w(TAG, "Patch for $fqcn INCOMPLETE: " +
                "+${missingCtors.size} ctors, +${missingMethods.size} methods, " +
                "+${missingFields.size} fields, +${problems.size} problems, " +
                "bodyChanged=$bodyChanged")
        }
        return Verification(
            ok, missingCtors, missingMethods, missingFields, problems,
            shadowsOriginal = shadows,
            bodyChanged = bodyChanged,
        )
    }

    // ------------------------------------------------------------------
    private fun Constructor<*>.signature(): String {
        // #45: SIMPLE names made foo.Bar and baz.Bar the same signature, so a
        // patch could change a parameter's package and still pass. Binary
        // names are the identity of the type.
        val params = parameterTypes.joinToString(", ") { it.name }
        return "$parameterCount params ($params)"
    }

    private fun Method.signature(): String {
        val params = parameterTypes.joinToString(", ") { it.name }
        val static = if (Modifier.isStatic(modifiers)) "static " else ""
        return "$static${returnType.name} $name($params)"
    }

    // ------------------------- class bytes & method bodies -------------------------

    private fun readOriginalClassBytes(
        originalClass: Class<*>,
        appClasspath: List<File>,
        classPath: String,
    ): ByteArray? {
        for (entry in appClasspath) {
            readClassBytesFromFile(entry, classPath)?.let { return it }
        }
        val codeSource = Attempt.of("read original class code source") {
            originalClass.protectionDomain?.codeSource?.location
        }
        readClassBytesFromLocation(codeSource, classPath)?.let { return it }
        return Attempt.of("read original class bytes as a resource") {
            originalClass.classLoader?.getResourceAsStream(classPath)?.use { it.readBytes() }
        }
    }

    private fun readPatchedClassBytes(
        patched: Class<*>,
        loader: ClassLoader,
        classPath: String,
        given: ByteArray?,
    ): ByteArray? {
        if (given != null) return given
        val codeSource = Attempt.of("read patch class code source") {
            patched.protectionDomain?.codeSource?.location
        }
        readClassBytesFromLocation(codeSource, classPath)?.let { return it }
        if (loader is URLClassLoader) {
            for (url in loader.getURLs()) {
                readClassBytesFromLocation(url, classPath)?.let { return it }
            }
        }
        return Attempt.of("read patch class bytes as a resource") {
            loader.getResourceAsStream(classPath)?.use { it.readBytes() }
        }
    }

    private fun readClassBytesFromLocation(
        location: java.net.URL?,
        classPath: String,
    ): ByteArray? {
        if (location == null) return null
        val file = Attempt.of("turn class location into a file") {
            File(location.toURI())
        } ?: return null
        return readClassBytesFromFile(file, classPath)
    }

    private fun readClassBytesFromFile(entry: File, classPath: String): ByteArray? = when {
        entry.isDirectory -> Attempt.of("read class bytes from a directory") {
            File(entry, classPath).takeIf { it.isFile }?.readBytes()
        }
        entry.isFile && entry.name.endsWith(".jar", ignoreCase = true) -> Attempt.of("read class bytes from a jar") {
            JarFile(entry).use { jar ->
                jar.getJarEntry(classPath)?.let { e ->
                    jar.getInputStream(e).use { it.readBytes() }
                }
            }
        }
        else -> null
    }

    /**
     * Per-method/constructor SHA-256 of the JVM `Code` attribute bytecode.
     * Shape-only checks cannot tell a real fix from a same-body rewrite; this
     * parses the class file constant pool and member tables to compare the
     * actual instruction bytes of every method and constructor.
     */
    private fun methodBodies(classBytes: ByteArray): Map<String, String>? {
        return try {
            val input = DataInputStream(ByteArrayInputStream(classBytes))
            if (input.readInt() != 0xCAFEBABE.toInt()) return null
            input.readUnsignedShort()
            input.readUnsignedShort()

            val cpCount = input.readUnsignedShort()
            val utf8 = HashMap<Int, String>()
            val cp = arrayOfNulls<Any>(cpCount)
            var index = 1
            while (index < cpCount) {
                val tag = input.readUnsignedByte()
                when (tag) {
                    1 -> {
                        val len = input.readUnsignedShort()
                        val bytes = ByteArray(len)
                        input.readFully(bytes)
                        val value = String(bytes, Charsets.UTF_8)
                        utf8[index] = value
                        cp[index] = value
                    }
                    3 -> cp[index] = CpEntry("int", text = input.readInt().toString())
                    4 -> cp[index] = CpEntry("float", text = Integer.toHexString(input.readInt()))
                    5 -> {
                        cp[index] = CpEntry("long", text = input.readLong().toString())
                        index++ // long and double take two constant-pool slots
                    }
                    6 -> {
                        cp[index] = CpEntry("double", text = java.lang.Long.toHexString(input.readLong()))
                        index++
                    }
                    7 -> cp[index] = CpEntry("class", a = input.readUnsignedShort())
                    8 -> cp[index] = CpEntry("string", a = input.readUnsignedShort())
                    9 -> cp[index] = CpEntry(
                        "field", a = input.readUnsignedShort(), b = input.readUnsignedShort())
                    10 -> cp[index] = CpEntry(
                        "method", a = input.readUnsignedShort(), b = input.readUnsignedShort())
                    11 -> cp[index] = CpEntry(
                        "ifaceMethod", a = input.readUnsignedShort(), b = input.readUnsignedShort())
                    12 -> cp[index] = CpEntry(
                        "nat", a = input.readUnsignedShort(), b = input.readUnsignedShort())
                    15 -> cp[index] = CpEntry(
                        "handle", a = input.readUnsignedByte(), b = input.readUnsignedShort())
                    16 -> cp[index] = CpEntry("methodType", a = input.readUnsignedShort())
                    17 -> cp[index] = CpEntry(
                        "dynamic", a = input.readUnsignedShort(), b = input.readUnsignedShort())
                    18 -> cp[index] = CpEntry(
                        "invokeDynamic", a = input.readUnsignedShort(), b = input.readUnsignedShort())
                    19 -> cp[index] = CpEntry("module", a = input.readUnsignedShort())
                    20 -> cp[index] = CpEntry("package", a = input.readUnsignedShort())
                    else -> return null
                }
                index++
            }

            skipFully(input, 6) // access_flags, this_class, super_class
            val interfacesCount = input.readUnsignedShort()
            skipFully(input, interfacesCount * 2)

            // fields: access, name, descriptor, attributes
            val fieldsCount = input.readUnsignedShort()
            repeat(fieldsCount) {
                skipFully(input, 6)
                skipAttributeTable(input)
            }

            val methodsCount = input.readUnsignedShort()
            val bodies = LinkedHashMap<String, String>()
            repeat(methodsCount) {
                skipFully(input, 2) // access_flags
                val nameIndex = input.readUnsignedShort()
                val descriptorIndex = input.readUnsignedShort()
                val name = utf8[nameIndex] ?: return null
                val descriptor = utf8[descriptorIndex] ?: return null
                val attributesCount = input.readUnsignedShort()
                var digest: String? = null
                repeat(attributesCount) {
                    val attributeNameIndex = input.readUnsignedShort()
                    val attributeName = utf8[attributeNameIndex]
                    val attributeLength = input.readInt()
                    if (attributeLength < 0) return null
                    if (attributeName == "Code") {
                        val info = ByteArray(attributeLength)
                        input.readFully(info)
                        // max_stack(2) + max_locals(2) + code_length(4) + code(...)
                        if (attributeLength >= 8) {
                            val codeLength =
                                ((info[4].toInt() and 0xFF) shl 24) or
                                    ((info[5].toInt() and 0xFF) shl 16) or
                                    ((info[6].toInt() and 0xFF) shl 8) or
                                    (info[7].toInt() and 0xFF)
                            if (codeLength >= 0 && 8 + codeLength <= info.size) {
                                val code = info.copyOfRange(8, 8 + codeLength)
                                // Constant-pool indices differ between compilers
                                // (Kotlin vs javac) even for the same body, so
                                // compare a canonical instruction stream with
                                // pool references resolved to their real targets.
                                digest = sha256Hex(
                                    normalizeCode(cp, code).toByteArray(Charsets.UTF_8),
                                )
                            }
                        }
                    } else {
                        skipFully(input, attributeLength)
                    }
                }
                // Abstract/native methods have no Code attribute; "no-code" is a
                // stable marker so an interface method does not count as a body.
                bodies["$name$descriptor"] = digest ?: "no-code"
            }
            bodies
        } catch (e: IOException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }

    private data class CpEntry(
        val kind: String,
        val a: Int = 0,
        val b: Int = 0,
        val text: String = "",
    )

    private fun cpToken(cp: Array<Any?>, index: Int): String = when (val e = cp.getOrNull(index)) {
        is String -> "utf8:$e"
        is CpEntry -> when (e.kind) {
            "int", "float", "long", "double" -> "${e.kind}:${e.text}"
            "class", "string", "methodType", "module", "package" ->
                "${e.kind}:${cpToken(cp, e.a)}"
            "field", "method", "ifaceMethod", "nat" ->
                "${e.kind}:${cpToken(cp, e.a)},${cpToken(cp, e.b)}"
            "dynamic", "invokeDynamic" -> "${e.kind}:${e.a},${cpToken(cp, e.b)}"
            "handle" -> "handle:${e.a},${cpToken(cp, e.b)}"
            else -> "?"
        }
        else -> "?"
    }

    /**
     * Canonical instruction stream: constant-pool references become their
     * resolved target names/constants, so the same body compiled by Kotlin and
     * javac hashes equal, while a changed constant, call, branch or instruction
     * changes the stream.
     */
    private fun normalizeCode(cp: Array<Any?>, code: ByteArray): String {
        fun u1(at: Int): Int = if (at in code.indices) code[at].toInt() and 0xFF else 0
        fun s1(at: Int): Int = u1(at).toByte().toInt()
        fun u2(at: Int): Int = (u1(at) shl 8) or u1(at + 1)
        fun s2(at: Int): Int = u2(at).toShort().toInt()
        fun s4(at: Int): Int =
            (u1(at) shl 24) or (u1(at + 1) shl 16) or (u1(at + 2) shl 8) or u1(at + 3)

        val out = StringBuilder()
        var pc = 0
        while (pc < code.size) {
            val op = u1(pc)
            out.append(pc).append(':').append(op)
            when (op) {
                0x12 -> {
                    out.append(' ').append(cpToken(cp, u1(pc + 1)))
                    pc += 2
                }
                0x13, 0x14 -> {
                    out.append(' ').append(cpToken(cp, u2(pc + 1)))
                    pc += 3
                }
                0x10 -> {
                    out.append(' ').append(s1(pc + 1))
                    pc += 2
                }
                0x11 -> {
                    out.append(' ').append(s2(pc + 1))
                    pc += 3
                }
                0x15, 0x16, 0x17, 0x18, 0x19,
                0x36, 0x37, 0x38, 0x39, 0x3a -> {
                    out.append(' ').append(u1(pc + 1))
                    pc += 2
                }
                0x84 -> {
                    out.append(' ').append(u1(pc + 1)).append(' ').append(s1(pc + 2))
                    pc += 3
                }
                0x99, 0x9a, 0x9b, 0x9c, 0x9d, 0x9e, 0x9f, 0xa0, 0xa1, 0xa2,
                0xa3, 0xa4, 0xa5, 0xa6, 0xa7, 0xa8, 0xc6, 0xc7 -> {
                    out.append(' ').append(s2(pc + 1))
                    pc += 3
                }
                0xa9 -> {
                    out.append(' ').append(u1(pc + 1))
                    pc += 2
                }
                0xaa -> {
                    val base = pc + 1 + ((4 - ((pc + 1) % 4)) % 4)
                    if (base + 12 > code.size) break
                    val default = s4(base)
                    val low = s4(base + 4)
                    val high = s4(base + 8)
                    val count = if (high >= low) high.toLong() - low + 1 else 0L
                    if (count < 0 || base + 12L + count * 4 > code.size) break
                    out.append(" switch:").append(default).append(',').append(low).append(',').append(high)
                    for (i in 0 until count.toInt()) {
                        out.append(',').append(s4(base + 12 + i * 4))
                    }
                    pc = base + 12 + count.toInt() * 4
                }
                0xab -> {
                    val base = pc + 1 + ((4 - ((pc + 1) % 4)) % 4)
                    if (base + 8 > code.size) break
                    val default = s4(base)
                    val pairs = s4(base + 4)
                    if (pairs < 0 || base + 8L + pairs.toLong() * 8 > code.size) break
                    out.append(" lookupswitch:").append(default).append(',').append(pairs)
                    for (i in 0 until pairs) {
                        out.append(',').append(s4(base + 8 + i * 8))
                            .append(':').append(s4(base + 12 + i * 8))
                    }
                    pc = base + 8 + pairs * 8
                }
                0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8 -> {
                    out.append(' ').append(cpToken(cp, u2(pc + 1)))
                    pc += 3
                }
                0xb9, 0xba -> {
                    out.append(' ').append(cpToken(cp, u2(pc + 1)))
                        .append(' ').append(u1(pc + 3))
                    pc += 5
                }
                0xbb, 0xbd, 0xc0, 0xc1 -> {
                    out.append(' ').append(cpToken(cp, u2(pc + 1)))
                    pc += 3
                }
                0xbc -> {
                    out.append(' ').append(u1(pc + 1))
                    pc += 2
                }
                0xc4 -> {
                    val sub = u1(pc + 1)
                    out.append(" wide ").append(sub)
                    if (sub == 0x84) {
                        out.append(' ').append(u2(pc + 2)).append(' ').append(s2(pc + 4))
                        pc += 6
                    } else {
                        out.append(' ').append(u2(pc + 2))
                        pc += 4
                    }
                }
                0xc5 -> {
                    out.append(' ').append(cpToken(cp, u2(pc + 1)))
                        .append(' ').append(u1(pc + 3))
                    pc += 4
                }
                0xc8, 0xc9 -> {
                    out.append(' ').append(s4(pc + 1))
                    pc += 5
                }
                else -> pc += 1
            }
            out.append('|')
        }
        return out.toString()
    }

    private fun skipAttributeTable(input: DataInputStream) {
        val count = input.readUnsignedShort()
        repeat(count) {
            skipFully(input, 2) // attribute_name_index
            val length = input.readInt()
            if (length < 0) throw IOException("negative class attribute length")
            skipFully(input, length)
        }
    }

    private fun skipFully(input: DataInputStream, count: Int) {
        var remaining = count
        val buffer = ByteArray(minOf(8192, maxOf(1, count)))
        while (remaining > 0) {
            val chunk = minOf(remaining, buffer.size)
            input.readFully(buffer, 0, chunk)
            remaining -= chunk
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
