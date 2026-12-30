package net.corda.core.serialization.internal

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import net.corda.core.contracts.Attachment
import net.corda.core.contracts.ContractAttachment
import net.corda.core.contracts.CordaRotatedKeys
import net.corda.core.contracts.RotatedKeys
import net.corda.core.contracts.TransactionVerificationException
import net.corda.core.contracts.TransactionVerificationException.OverlappingAttachmentsException
import net.corda.core.contracts.TransactionVerificationException.PackageOwnershipException
import net.corda.core.crypto.SecureHash
import net.corda.core.internal.JAVA_17_CLASS_FILE_MAJOR_VERSION
import net.corda.core.internal.JAVA_1_2_CLASS_FILE_MAJOR_VERSION
import net.corda.core.internal.JarSignatureCollector
import net.corda.core.internal.NamedCacheFactory
import net.corda.core.internal.PlatformVersionSwitches
import net.corda.core.internal.VisibleForTesting
import net.corda.core.internal.cordapp.targetPlatformVersion
import net.corda.core.internal.createInstancesOfClassesImplementing
import net.corda.core.internal.createSimpleCache
import net.corda.core.internal.entries
import net.corda.core.internal.toSynchronised
import net.corda.core.node.NetworkParameters
import net.corda.core.serialization.AMQP_ENVELOPE_CACHE_INITIAL_CAPACITY
import net.corda.core.serialization.AMQP_ENVELOPE_CACHE_PROPERTY
import net.corda.core.serialization.DESERIALIZATION_CACHE_PROPERTY
import net.corda.core.serialization.SerializationContext
import net.corda.core.serialization.SerializationCustomSerializer
import net.corda.core.serialization.SerializationFactory
import net.corda.core.serialization.SerializationWhitelist
import net.corda.core.serialization.SingletonSerializeAsToken
import net.corda.core.serialization.internal.AttachmentURLStreamHandlerFactory.toUrl
import net.corda.core.serialization.withWhitelist
import net.corda.core.utilities.contextLogger
import net.corda.core.utilities.debug
import net.corda.core.utilities.loggerFor
import java.io.IOException
import java.io.InputStream
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.net.JarURLConnection
import java.net.URL
import java.net.URLClassLoader
import java.net.URLConnection
import java.net.URLStreamHandler
import java.net.URLStreamHandlerFactory
import java.security.CodeSource
import java.security.MessageDigest
import java.security.Permission
import java.util.Locale
import java.util.ServiceLoader
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.jar.Attributes
import java.util.jar.Manifest
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.set

/**
 * A custom ClassLoader that knows how to load classes from a set of attachments. The attachments themselves only
 * need to provide JAR streams, and so could be fetched from a database, local disk, etc. Constructing an
 * AttachmentsClassLoader is somewhat expensive, as every attachment is scanned to ensure that there are no overlapping
 * file paths. In addition, every JAR is scanned to ensure that it doesn't violate the package namespace ownership
 * rules.
 *
 * @property params The network parameters fetched from the transaction for which this classloader was built.
 * @property sampleTxId The transaction ID that triggered the creation of this classloader. Because classloaders are cached
 *           this tx may be stale, that is, classloading might be triggered by the verification of some other transaction
 *           if not all code is invoked every time, however we want a txid for errors in case of attachment bogusness.
 */
class AttachmentsClassLoader(attachments: List<Attachment>,
                             val params: NetworkParameters,
                             private val sampleTxId: SecureHash,
                             isAttachmentTrusted: (Attachment) -> Boolean,
                             parent: ClassLoader = ClassLoader.getSystemClassLoader()) :
        URLClassLoader(attachments.map(::toUrl).toTypedArray(), parent) {

    companion object {
        private val log = contextLogger()

        init {
            // Apply our own URLStreamHandlerFactory to resolve attachments
            setOrDecorateURLStreamHandlerFactory()

            // Allow AttachmentsClassLoader to be used concurrently.
            registerAsParallelCapable()
        }

        // Jolokia and Json-simple are dependencies that were bundled by mistake within contract jars.
        // In the AttachmentsClassLoader we just block any class in those 2 packages.
        private val ignoreDirectories = listOf("org/jolokia/", "org/json/simple/")
        private val ignorePackages = ignoreDirectories.map { it.replace('/', '.') }

        /**
         * Apply our custom factory either directly, if `URL.setURLStreamHandlerFactory` has not been called yet,
         * or use a decorator and reflection to bypass the single-call-per-JVM restriction otherwise.
         */
        private fun setOrDecorateURLStreamHandlerFactory() {
            try {
                URL.setURLStreamHandlerFactory(AttachmentURLStreamHandlerFactory)
            } catch (e: Error) {
                log.warn("The URLStreamHandlerFactory was already set in the JVM. Please be aware that this is not recommended.")
                val factoryField = URL::class.java.getDeclaredField("factory").apply { isAccessible = true }
                // Retrieve the field "streamHandlerLock" of the class URL that
                // is the lock used to synchronize access to the protocol handlers
                val lockField = URL::class.java.getDeclaredField("streamHandlerLock").apply { isAccessible = true }
                // It is a private field so we need to make it accessible
                val existingFactory = factoryField.get(null) as URLStreamHandlerFactory?
                // Use the same lock to reset the factory
                synchronized(lockField.get(null)) {
                    // Reset the value to prevent Error due to a factory already defined
                    factoryField.set(null, null)
                    // Set our custom factory and wrap the current one into it
                    URL.setURLStreamHandlerFactory { protocol ->
                        // route between our own and the pre-existing factory
                        AttachmentURLStreamHandlerFactory.createURLStreamHandler(protocol)
                                ?: existingFactory?.createURLStreamHandler(protocol)
                    }
                }
            }
        }
    }

    init {

        // Make some preliminary checks to ensure that we're not loading invalid attachments.

        // All attachments need to be valid JAR or ZIP files.
        for (attachment in attachments) {
            if (!isZipOrJar(attachment)) throw TransactionVerificationException.InvalidAttachmentException(sampleTxId, attachment.id)
        }

        // Until we have a sandbox to run untrusted code we need to make sure that any loaded class file was whitelisted by the node administrator.
        val untrusted = attachments
                .filter(::containsClasses)
                .filterNot(isAttachmentTrusted)
                .map(Attachment::id)

        if (untrusted.isNotEmpty()) {
            log.warn("Cannot verify transaction $sampleTxId as the following attachment IDs are untrusted: $untrusted." +
                    "You will need to manually install the CorDapp to whitelist it for use.")
            throw TransactionVerificationException.UntrustedAttachmentsException(sampleTxId, untrusted)
        }

        // Enforce the no-overlap and package ownership rules.
        checkAttachments(attachments)
    }

    private class AttachmentHashContext(val buffer: ByteArray = ByteArray(DEFAULT_BUFFER_SIZE))

    private fun hash(inputStream : InputStream, ctx : AttachmentHashContext) : SecureHash.SHA256 {
        val md = MessageDigest.getInstance(SecureHash.SHA2_256)
        while(true) {
            val read = inputStream.read(ctx.buffer)
            if(read <= 0) break
            md.update(ctx.buffer, 0, read)
        }
        return SecureHash.createSHA256(md.digest())
    }

    private fun isZipOrJar(attachment: Attachment) = attachment.openAsJAR().use { jar ->
        jar.nextEntry != null
    }

    private fun containsClasses(attachment: Attachment): Boolean {
        return attachment.openAsJAR().use { it.entries().any { entry -> entry.name.endsWith(".class", ignoreCase = true) } }
    }

    // This function attempts to strike a balance between security and usability when it comes to the no-overlap rule.
    // TODO - investigate potential exploits.
    private fun shouldCheckForNoOverlap(path: String, targetPlatformVersion: Int): Boolean {
        require(path.lowercase() == path)
        require(!path.contains('\\'))

        return when {
            path.endsWith('/') -> false                     // Directories (packages) can overlap.
            targetPlatformVersion < PlatformVersionSwitches.IGNORE_JOLOKIA_JSON_SIMPLE_IN_CORDAPPS &&
                    ignoreDirectories.any { path.startsWith(it) } -> false    // Ignore jolokia and json-simple for old cordapps.
            path.endsWith(".class") -> true                 // All class files need to be unique.
            !path.startsWith("meta-inf") -> true            // All files outside of META-INF need to be unique.
            (path == "meta-inf/services/net.corda.core.serialization.serializationwhitelist") -> false // Allow overlapping on the SerializationWhitelist.
            path.startsWith("meta-inf/services") -> true    // Services can't overlap to prevent a malicious party from injecting additional implementations of an interface used by a contract.
            else -> false                                          // This allows overlaps over any non-class files in "META-INF" - except 'services'.
        }
    }

    @Suppress("ThrowsCount", "ComplexMethod", "NestedBlockDepth")
    private fun checkAttachments(attachments: List<Attachment>) {
        require(attachments.isNotEmpty()) {
            "Transaction attachments list is empty. This can happen if verifying a legacy transaction (4.11 or older) with " +
                    "LedgerTransaction.verify(). Try using SignedTransaction.verify() instead."
        }

        // Here is where we enforce the no-overlap and package ownership rules.
        //
        // The no-overlap rule states that a transaction which has multiple attachments defining different files for
        // the same file path is invalid. It's an important part of the security model and blocks various sorts of
        // attacks.
        //
        // Consider the case of a transaction with two attachments, A and B. Attachment B satisfies the constraint
        // on the transaction's states, and thus should be bound by the logic imposed by the contract logic in that
        // attachment. But if attachment A were to supply a different class file with the same file name, then the
        // usual Java classpath semantics would apply and it'd end up being contract A that gets executed, not B.
        // This would prevent you from reasoning about the semantics and transitional logic applied to a state; in
        // effect the ledger would be open to arbitrary malicious changes.
        //
        // There are several variants of this attack that mean we must enforce the no-overlap rule on every file.
        // For instance the attacking attachment may override an inner class of the contract class, or a dependency.
        // However some files do normally overlap between JARs, like manifest files and others under META-INF. Those
        // do not affect code execution and are excluded.
        //
        // Package ownership rules are intended to avoid attacks in which the adversaries define classes in victim
        // namespaces. Whilst the constraints and attachments mechanism would keep these logically separated on the
        // ledger itself, once such states are serialised and deserialised again e.g. across RPC, to XML or JSON
        // then the origin of the code may be lost and only the fully qualified class name may remain. To avoid
        // attacks on externally connected systems that only consider type names, we allow people to formally
        // claim their parts of the Java package namespace via registration with the zone operator.

        val classLoaderEntries = mutableMapOf<String, SecureHash>()
        val ctx = AttachmentHashContext()
        for (attachment in attachments) {
            // We may have been given an attachment loaded from the database in which case, important info like
            // signers is already calculated.
            val signers = if (attachment is ContractAttachment) {
                attachment.signerKeys
            } else {
                // The call below reads the entire JAR and calculates all the public keys that signed the JAR.
                // It also verifies that there are no mismatches, like a JAR with two signers where some files
                // are signed by key A and others only by key B.
                //
                // The process of iterating every file of an attachment is important because JAR signature
                // checks are only applied during a file read. Merely opening a signed JAR does not imply
                // the files within it are correctly signed, but, we wish to verify package ownership
                // at this point during construction because otherwise we may conclude a JAR is properly
                // signed by the owners of the packages, even if it's not. We'd eventually discover that fact
                // when trying to read the class file to use it, but if we'd made any decisions based on
                // perceived correctness of the signatures or package ownership already, that would be too late.
                attachment.openAsJAR().use(JarSignatureCollector::collectSigners)
            }

            // Now open it again to compute the overlap and package ownership data.
            attachment.openAsJAR().use { jar ->

                val targetPlatformVersion = jar.manifest?.targetPlatformVersion ?: 1
                while (true) {
                    val entry = jar.nextJarEntry ?: break
                    if (entry.isDirectory) continue

                    // We already verified that paths are not strange/game playing when we inserted the attachment
                    // into the storage service. So we don't need to repeat it here.
                    //
                    // We forbid files that differ only in case, or path separator to avoid issues for Windows/Mac developers where the
                    // filesystem tries to be case insensitive. This may break developers who attempt to use ProGuard.
                    //
                    // Also convert to Unix path separators as all resource/class lookups will expect this.
                    val path = entry.name.lowercase(Locale.US).replace('\\', '/')

                    // Namespace ownership. We only check class files: resources are loaded relative to a JAR anyway.
                    if (path.endsWith(".class")) {
                        // Get the package name from the file name. Inner classes separate their names with $ not /
                        // in file names so they are not a problem.
                        val pkgName = path
                                .dropLast(".class".length)
                                .replace('/', '.')
                                .split('.')
                                .dropLast(1)
                                .joinToString(".")
                        for ((namespace, pubkey) in params.packageOwnership) {
                            // Note that due to the toLowerCase() call above, we'll be comparing against a lowercased
                            // version of the ownership claim.
                            val ns = namespace.lowercase(Locale.US)
                            // We need an additional . to avoid matching com.foo.Widget against com.foobar.Zap
                            if (pkgName == ns || pkgName.startsWith("$ns.")) {
                                if (pubkey !in signers)
                                    throw PackageOwnershipException(sampleTxId, attachment.id, path, pkgName)
                            }
                        }
                    }

                    // Some files don't need overlap checking because they don't affect the way the code runs.
                    if (!shouldCheckForNoOverlap(path, targetPlatformVersion)) continue

                    // This calculates the hash of the current entry because the JarInputStream returns only the current entry.
                    val currentHash = hash(jar, ctx)

                    // If 2 entries are identical, it means the same file is present in both attachments, so that is ok.
                    val previousFileHash = classLoaderEntries[path]
                    when {
                        previousFileHash == null -> {
                            log.debug { "Adding new entry for $path" }
                            classLoaderEntries[path] = currentHash
                        }
                        currentHash == previousFileHash -> log.debug { "Duplicate entry $path has same content hash $currentHash" }
                        else -> {
                            log.debug { "Content hash differs for $path" }
                            throw OverlappingAttachmentsException(sampleTxId, path)
                        }
                    }
                }
            }
            log.debug { "${classLoaderEntries.size} classloaded entries for $attachment" }
        }
    }

    /**
     * Required to prevent classes that were excluded from the no-overlap check from being loaded by contract code.
     * As it can lead to non-determinism.
     */
    override fun loadClass(name: String, resolve: Boolean): Class<*>? {
        if (ignorePackages.any { name.startsWith(it) }) {
            throw ClassNotFoundException(name)
        }
        return super.loadClass(name, resolve)
    }

    /**
     * A class of an attachment that was built against the `javax.persistence` API alone (a CorDapp built for Corda 4.14 or earlier) is
     * defined with its references to that API renamed to `jakarta.persistence`, which is the one on the classpath since Corda 4.15 (see
     * [JavaxPersistenceRenamer]). Without it such a class only loads as long as it uses the API in annotations alone, which the JVM drops
     * when it cannot find their types: a class that names a `javax.persistence` type in its code or in the signatures of its members
     * fails with a [NoClassDefFoundError], and the verification of every transaction that reaches it fails with it. The attachment is
     * not touched, so its hash and its signers are what they were.
     *
     * Every other class is defined by [URLClassLoader] as before. A converted class is given what [URLClassLoader] would have given it:
     * the code source (the attachment's URL and the signers of the class file) and the package, defined from the manifest of the
     * attachment or checked against its sealing.
     */
    override fun findClass(name: String): Class<*> {
        val converted = try {
            convertedClass(name)
        } catch (e: IOException) {
            throw ClassNotFoundException(name, e)
        }
        if (converted == null) return super.findClass(name)
        defineOrVerifyPackage(name, converted.manifest, converted.codeSource.location)
        return defineClass(name, converted.bytes, 0, converted.bytes.size, converted.codeSource)
    }

    private class ConvertedClass(val bytes: ByteArray, val codeSource: CodeSource, val manifest: Manifest?)

    /** The class [name] converted to `jakarta.persistence`, or null if it is not in the attachments or is not to be converted. */
    private fun convertedClass(name: String): ConvertedClass? {
        val resource = findResource(name.replace('.', '/') + ".class") ?: return null
        // The location of the attachment as URLClassLoader has it. The class file is read through the "runtime" form of the URL, which
        // is how URLClassLoader itself opens the attachment: the same cached jar file, and the same entry of a multi-release jar.
        val attachmentUrl = (resource.openConnection() as? JarURLConnection)?.jarFileURL ?: return null
        val connection = URL(resource, "#runtime").openConnection() as? JarURLConnection ?: return null
        // Everything is taken from the connection before its stream is closed. If URL connections do not use caches (a JVM-wide
        // setting that any code in the process can change), closing the stream also closes the jar file, and the manifest of an
        // unsigned attachment could no longer be read.
        val (originalBytes, codeSigners, manifest) = connection.inputStream.use { input ->
            val classBytes = input.readBytes()
            if (!JavaxPersistenceRenamer.isConverted(name, classBytes)) return null
            // The signers of a jar entry are only known once the entry has been read in full, which it has been above.
            Triple(classBytes, connection.jarEntry?.codeSigners, connection.manifest)
        }
        val bytes = try {
            JavaxPersistenceRenamer.toJakartaPersistence(originalBytes)
        } catch (e: RuntimeException) {
            // Not a class file ASM can read; it is defined as it is, to succeed or fail as it would have.
            log.warn("The class $name of the attachment $attachmentUrl refers to javax.persistence but cannot be converted to " +
                    "jakarta.persistence; it is loaded as it is", e)
            return null
        } catch (e: LinkageError) {
            // ASM is missing from the classpath or is an incompatible version. A class that refers to javax.persistence only in its
            // annotations loaded before the conversion existed and must still load, so it is defined as it is here too.
            log.warn("The class $name of the attachment $attachmentUrl refers to javax.persistence but cannot be converted to " +
                    "jakarta.persistence, as ASM cannot be used; it is loaded as it is", e)
            return null
        }
        log.debug { "Converted the class $name of the attachment $attachmentUrl from javax.persistence to jakarta.persistence" }
        return ConvertedClass(bytes, CodeSource(attachmentUrl, codeSigners), manifest)
    }

    /**
     * Defines the package of [className] from the manifest of its attachment, as [URLClassLoader] does, or, if the package is already
     * defined, verifies sealing the way [URLClassLoader] does: a sealed package accepts classes from its own attachment only, and a
     * package first defined unsealed cannot be sealed by a later attachment.
     */
    private fun defineOrVerifyPackage(className: String, manifest: Manifest?, attachmentUrl: URL) {
        if ('.' !in className) return
        val packageName = className.substringBeforeLast('.')
        val existing = getDefinedPackage(packageName)
        if (existing != null) {
            verifySealing(existing, manifest, attachmentUrl)
            return
        }
        try {
            if (manifest != null) {
                definePackage(packageName, manifest, attachmentUrl)
            } else {
                definePackage(packageName, null, null, null, null, null, null, null)
            }
        } catch (e: IllegalArgumentException) {
            // Defined concurrently by another thread; verify against what it defined.
            verifySealing(getDefinedPackage(packageName) ?: throw e, manifest, attachmentUrl)
        }
    }

    private fun verifySealing(pkg: Package, manifest: Manifest?, attachmentUrl: URL) {
        if (pkg.isSealed) {
            if (!pkg.isSealed(attachmentUrl)) throw SecurityException("sealing violation: package ${pkg.name} is sealed")
        } else if (manifest != null && isSealed(pkg.name, manifest)) {
            throw SecurityException("sealing violation: can't seal package ${pkg.name}: already loaded")
        }
    }

    /** Whether [manifest] seals [packageName]: its own section, or else the main attributes, says `Sealed: true`. */
    private fun isSealed(packageName: String, manifest: Manifest): Boolean {
        val sealed = manifest.getAttributes(packageName.replace('.', '/') + "/")?.getValue(Attributes.Name.SEALED)
                ?: manifest.mainAttributes.getValue(Attributes.Name.SEALED)
        return "true".equals(sealed, ignoreCase = true)
    }
}

/**
 * This is just a factory that provides caches to optimise expensive construction/loading of classloaders, serializers,
 * whitelisted classes.
 */
@VisibleForTesting
object AttachmentsClassLoaderBuilder {
    private const val CACHE_SIZE = 16
    private const val STRONG_REFERENCE_TO_CACHED_SERIALIZATION_CONTEXT = "cachedSerializationContext"

    private val fallBackCache: AttachmentsClassLoaderCache = AttachmentsClassLoaderSimpleCacheImpl(CACHE_SIZE)

    /**
     * Runs the given block with serialization execution context set up with a (possibly cached) attachments classloader.
     *
     * @param txId The transaction ID that triggered this request; it's unused except for error messages and exceptions that can occur during setup.
     */
    @Suppress("LongParameterList")
    fun <T> withAttachmentsClassLoaderContext(attachments: List<Attachment>,
                                              params: NetworkParameters,
                                              txId: SecureHash,
                                              isAttachmentTrusted: (Attachment) -> Boolean,
                                              parent: ClassLoader = ClassLoader.getSystemClassLoader(),
                                              attachmentsClassLoaderCache: AttachmentsClassLoaderCache?,
                                              block: (SerializationContext) -> T): T {
        val attachmentIds = attachments.mapTo(LinkedHashSet(), Attachment::id)

        val cache = if (attachmentsClassLoaderCache is AttachmentsClassLoaderForRotatedKeysOnlyImpl) fallBackCache else
                          attachmentsClassLoaderCache ?: fallBackCache
        val cachedSerializationContext = cache.computeIfAbsent(AttachmentsClassLoaderKey(attachmentIds, params)) { key ->
            // Create classloader and load serializers, whitelisted classes
            val transactionClassLoader = AttachmentsClassLoader(attachments, key.params, txId, isAttachmentTrusted, parent)
            val serializers = try {
                createInstancesOfClassesImplementing(transactionClassLoader, SerializationCustomSerializer::class.java,
                        JAVA_1_2_CLASS_FILE_MAJOR_VERSION..JAVA_17_CLASS_FILE_MAJOR_VERSION)
            } catch (ex: UnsupportedClassVersionError) {
                throw TransactionVerificationException.UnsupportedClassVersionError(txId, ex.message!!, ex)
            }
            val whitelistedClasses = ServiceLoader.load(SerializationWhitelist::class.java, transactionClassLoader)
                    .flatMap(SerializationWhitelist::whitelist)

            // Create a new serializationContext for the current transaction. In this context we will forbid
            // deserialization of objects from the future, i.e. disable forwards compatibility. This is to ensure
            // that app logic doesn't ignore newly added fields or accidentally downgrade data from newer state
            // schemas to older schemas by discarding fields.
            SerializationFactory.defaultFactory.defaultContext
                    .withPreventDataLoss()
                    .withClassLoader(transactionClassLoader)
                    .withWhitelist(whitelistedClasses)
                    .withCustomSerializers(serializers)
                    .withoutCarpenter()
        }

        val serializationContext = cachedSerializationContext.withProperties(mapOf(
                // Duplicate the SerializationContext from the cache and give
                // it these extra properties, just for this transaction.
                // However, keep a strong reference to the cached SerializationContext so we can
                // leverage the power of WeakReferences in the AttachmentsClassLoaderCacheImpl to figure
                // out when all these have gone out of scope by the BasicVerifier going out of scope.
                AMQP_ENVELOPE_CACHE_PROPERTY to HashMap<Any, Any>(AMQP_ENVELOPE_CACHE_INITIAL_CAPACITY),
                DESERIALIZATION_CACHE_PROPERTY to HashMap<Any, Any>(),
                STRONG_REFERENCE_TO_CACHED_SERIALIZATION_CONTEXT to cachedSerializationContext
        ))

        // Deserialize all relevant classes in the transaction classloader.
        return SerializationFactory.defaultFactory.withCurrentContext(serializationContext) {
            block(serializationContext)
        }
    }
}

/**
 * Registers a new internal "attachment" protocol.
 * This will not be exposed as an API.
 */
object AttachmentURLStreamHandlerFactory : URLStreamHandlerFactory {
    internal const val attachmentScheme = "attachment"

    private val uniqueness = AtomicLong(0)

    private val loadedAttachments: AttachmentsHolder = AttachmentsHolderImpl()

    override fun createURLStreamHandler(protocol: String): URLStreamHandler? {
        return if (attachmentScheme == protocol) {
            AttachmentURLStreamHandler
        } else null
    }

    @Synchronized
    fun toUrl(attachment: Attachment): URL {
        // The path must start with '/', i.e. "attachment:/<id>?<n>". ClassGraph (4.8.144 onwards) turns each classpath URL into a string
        // and back. Without the '/' it reads "attachment:<id>?<n>" as a relative file path, so classes inside the attachment are never
        // found (e.g. custom serializers and serialization whitelists during transaction verification).
        val uniqueURL = URL(attachmentScheme, "", -1, "/${attachment.id}?${uniqueness.getAndIncrement()}", AttachmentURLStreamHandler)
        loadedAttachments[uniqueURL] = attachment
        return uniqueURL
    }

    @VisibleForTesting
    fun loadedAttachmentsSize(): Int = loadedAttachments.size

    private object AttachmentURLStreamHandler : URLStreamHandler() {
        override fun openConnection(url: URL): URLConnection {
            if (url.protocol != attachmentScheme) throw IOException("Cannot handle protocol: ${url.protocol}")
            val attachment = loadedAttachments[url] ?: throw IOException("Could not load url: $url .")
            return AttachmentURLConnection(url, attachment)
        }

        override fun equals(attachmentUrl: URL, otherURL: URL?): Boolean {
            if (attachmentUrl.protocol != otherURL?.protocol) return false
            require(attachmentUrl.protocol == attachmentScheme) { "Cannot handle protocol: ${attachmentUrl.protocol}" }
            return attachmentUrl.file == otherURL?.file
        }

        override fun hashCode(url: URL): Int {
            require(url.protocol == attachmentScheme) { "Cannot handle protocol: ${url.protocol}" }
            return url.file.hashCode()
        }
    }
}

interface AttachmentsHolder {
    val size: Int
    fun getKey(key: URL): URL?
    operator fun get(key: URL): Attachment?
    operator fun set(key: URL, value: Attachment)
}

private class AttachmentsHolderImpl : AttachmentsHolder {
    private val attachments = WeakHashMap<URL, Pair<WeakReference<URL>, Attachment>>().toSynchronised()

    override val size: Int get() = attachments.size

    override fun getKey(key: URL): URL? {
        return attachments[key]?.first?.get()
    }

    override fun get(key: URL): Attachment? {
        return attachments[key]?.second
    }

    override fun set(key: URL, value: Attachment) {
        attachments[key] = WeakReference(key) to value
    }
}

interface AttachmentsClassLoaderCache {
    val rotatedKeys: RotatedKeys
    fun computeIfAbsent(
            key: AttachmentsClassLoaderKey,
            mappingFunction: (AttachmentsClassLoaderKey) -> SerializationContext
    ): SerializationContext
}

class AttachmentsClassLoaderCacheImpl(cacheFactory: NamedCacheFactory, override val rotatedKeys: RotatedKeys = CordaRotatedKeys.keys) : SingletonSerializeAsToken(), AttachmentsClassLoaderCache {
    private class ToBeClosed(
        serializationContext: SerializationContext,
        val classLoaderToClose: AutoCloseable,
        val cacheKey: AttachmentsClassLoaderKey,
        queue: ReferenceQueue<SerializationContext>
   ) : WeakReference<SerializationContext>(serializationContext, queue)

    private val logger = loggerFor<AttachmentsClassLoaderCacheImpl>()
    private val toBeClosed = ConcurrentHashMap.newKeySet<ToBeClosed>()
    private val expiryQueue = ReferenceQueue<SerializationContext>()

    private fun purgeExpiryQueue() {
        // Close the AttachmentsClassLoader for every SerializationContext
        // that has already been garbage-collected.
        while (true) {
            val head = expiryQueue.poll() as? ToBeClosed ?: break
            if (!toBeClosed.remove(head)) {
                logger.warn("Reaped unexpected serialization context for {}", head.cacheKey)
            }

            try {
                head.classLoaderToClose.close()
            } catch (e: Exception) {
                logger.warn("Error destroying serialization context for ${head.cacheKey}", e)
            }
        }
    }

    private val cache: Cache<AttachmentsClassLoaderKey, SerializationContext> = cacheFactory.buildNamed(
            // Schedule for closing the deserialization classloaders when we evict them
            // to release any resources they may be holding.
            Caffeine.newBuilder().removalListener { key, context, _ ->
                (context?.deserializationClassLoader as? AutoCloseable)?.also { autoCloseable ->
                    // ClassLoader to be closed once the BasicVerifier, which has a strong
                    // reference chain to this SerializationContext, has gone out of scope.
                    toBeClosed += ToBeClosed(context, autoCloseable, key!!, expiryQueue)
                }

                // Reap any entries which have been garbage-collected.
                purgeExpiryQueue()
            }, "AttachmentsClassLoader_cache"
    )

    override fun computeIfAbsent(
            key: AttachmentsClassLoaderKey,
            mappingFunction: (AttachmentsClassLoaderKey) -> SerializationContext
    ): SerializationContext {
        purgeExpiryQueue()
        return cache.get(key, mappingFunction)  ?: throw NullPointerException("null returned from cache mapping function")
    }
}

class AttachmentsClassLoaderSimpleCacheImpl(cacheSize: Int, override val rotatedKeys: RotatedKeys = CordaRotatedKeys.keys) : AttachmentsClassLoaderCache {
    private val cache: MutableMap<AttachmentsClassLoaderKey, SerializationContext>
            = createSimpleCache<AttachmentsClassLoaderKey, SerializationContext>(cacheSize).toSynchronised()

    override fun computeIfAbsent(
            key: AttachmentsClassLoaderKey,
            mappingFunction: (AttachmentsClassLoaderKey) -> SerializationContext
    ): SerializationContext {
        return cache.computeIfAbsent(key, mappingFunction)
    }
}

class AttachmentsClassLoaderForRotatedKeysOnlyImpl(override val rotatedKeys: RotatedKeys = CordaRotatedKeys.keys) : AttachmentsClassLoaderCache {
    override fun computeIfAbsent(key: AttachmentsClassLoaderKey, mappingFunction: (AttachmentsClassLoaderKey) -> SerializationContext): SerializationContext {
        throw NotImplementedError("AttachmentsClassLoaderForRotatedKeysOnlyImpl.computeIfAbsent should never be called. Should be replaced by the fallback cache")
    }
}

// We use a set here because the ordering of attachments doesn't affect code execution, due to the no
// overlap rule, and attachments don't have any particular ordering enforced by the builders. So we
// can just do unordered comparisons here. But the same attachments run with different network parameters
// may behave differently, so that has to be a part of the cache key.
data class AttachmentsClassLoaderKey(val hashes: Set<SecureHash>, val params: NetworkParameters)

private class AttachmentURLConnection(url: URL, private val attachment: Attachment) : URLConnection(url) {
    override fun getContentLengthLong(): Long = attachment.size.toLong()
    override fun getInputStream(): InputStream = attachment.open()
    /**
     * Define the permissions that [AttachmentsClassLoader] will need to
     * use this [URL]. The attachment is stored in memory, and so we
     * don't need any extra permissions here. But if we don't override
     * [getPermission] then [AttachmentsClassLoader] will assign the
     * default permission of ALL_PERMISSION to these classes'
     * [java.security.ProtectionDomain]. This would be a security hole!
     */
    override fun getPermission(): Permission? = null
    override fun connect() {
        connected = true
    }
}
