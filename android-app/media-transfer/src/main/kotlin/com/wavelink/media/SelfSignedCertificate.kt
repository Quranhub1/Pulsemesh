package com.wavelink.media

import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Security
import java.security.cert.X509Certificate
import java.util.Date
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/**
 * Generates a self-signed RSA certificate for the local browser portal.
 *
 * The portal is a trusted-LAN convenience, not a public CA service. The certificate includes
 * DNS `localhost` and IP SANs for the local IPv4 addresses so a browser can match the URL it
 * opens. Clients must still accept the self-signed certificate (or pin it); the portal token
 * remains an independent authorization check.
 */
object SelfSignedCertificate {
    fun generate(ipAddresses: List<String>): Pair<X509Certificate, PrivateKey> {
        if (Security.getProvider("BC") == null) Security.addProvider(BouncyCastleProvider())
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        val keyPair = generator.generateKeyPair()
        val now = Date()
        val subject = X500Name("CN=Pulsemesh Local Portal")
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(System.currentTimeMillis()),
            now,
            Date(now.time + 365L * 24 * 60 * 60 * 1000),
            subject,
            keyPair.public
        )

        val names = mutableListOf<GeneralName>(GeneralName(GeneralName.dNSName, "localhost"))
        ipAddresses.distinct().forEach { ip ->
            val address = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return@forEach
            val bytes = if (address is Inet4Address) address.address else address.address
            names += GeneralName(GeneralName.iPAddress, DEROctetString(bytes))
        }
        builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(names.toTypedArray()))
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))

        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val certificate = JcaX509CertificateConverter().setProvider("BC").getCertificate(builder.build(signer))
        return certificate to keyPair.private
    }
}