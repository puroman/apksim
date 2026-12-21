package dev.apksim.composeapp

import android.os.RecoverySystem
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.SignatureException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * RecoverySystem.verifyPackage checks an update package's signature over the whole file: a detached PKCS #7 block in
 * the ZIP's comment. The framework reads it with sun.security.pkcs, which a JVM's java.base keeps to itself, so any
 * signed package threw IllegalAccessError (issue 1078). The blocks here were made with OpenSSL (`openssl cms -sign
 * -binary`): one as Android's signing tool makes them (RSA, `-noattr`), one with an EC key and signed attributes.
 */
@RunWith(AndroidJUnit4::class)
class RecoverySystemTest {
  @get:Rule val folder = TemporaryFolder()

  /** The ZIP without its comment's length (which the signature leaves out), then the comment: the block and its footer. */
  private fun signedPackage(block: ByteArray, zip: ByteArray = bytes(ZIP)): File {
    val comment = "signed by a test".toByteArray() + 0 + block
    val size = comment.size + 6
    val fromEnd = block.size + 6
    val footer = byteArrayOf(fromEnd.toByte(), (fromEnd shr 8).toByte(), -1, -1, size.toByte(), (size shr 8).toByte())
    return folder.newFile().apply {
      writeBytes(zip.copyOf(zip.size - 2) + byteArrayOf(size.toByte(), (size shr 8).toByte()) + comment + footer)
    }
  }

  /** What a device has as /system/etc/security/otacerts.zip. */
  private fun trusted(vararg certs: String): File {
    val zip = ByteArrayOutputStream()
    ZipOutputStream(zip).use { out ->
      certs.forEachIndexed { i, cert ->
        out.putNextEntry(ZipEntry("cert$i.x509.pem"))
        out.write(bytes(cert))
      }
    }
    return folder.newFile().apply { writeBytes(zip.toByteArray()) }
  }

  private fun assertRejected(message: String, pkg: File, certs: File) {
    val e = assertThrows(SignatureException::class.java) { RecoverySystem.verifyPackage(pkg, null, certs) }
    assertEquals(message, e.message)
  }

  @Test
  fun acceptsAPackageSignedByATrustedKey() {
    val progress = mutableListOf<Int>()
    RecoverySystem.verifyPackage(signedPackage(bytes(RSA_CMS)), { progress += it }, trusted(EC_CERT, RSA_CERT))
    assertEquals(0, progress.first())
    assertEquals(100, progress.last())
    RecoverySystem.verifyPackage(signedPackage(bytes(EC_CMS)), null, trusted(EC_CERT))
  }

  @Test
  fun rejectsATamperedPackage() {
    val zip = bytes(ZIP)
    val at = String(zip, Charsets.ISO_8859_1).indexOf("an update")
    assertTrue(at > 0)
    zip[at] = 'A'.code.toByte()
    assertRejected("signature digest verification failed", signedPackage(bytes(RSA_CMS), zip), trusted(RSA_CERT))
    assertRejected("signature digest verification failed", signedPackage(bytes(EC_CMS), zip), trusted(EC_CERT))
  }

  @Test
  fun rejectsATamperedSignature() {
    val block = bytes(RSA_CMS)
    block[block.size - 1] = (block[block.size - 1] + 1).toByte()
    assertRejected("signature digest verification failed", signedPackage(block), trusted(RSA_CERT))
  }

  @Test
  fun malformedBlocksThrowWhatVerifyPackageDeclares() {
    // An ECDSA signature that is no DER sequence: the provider cannot read it, which is not the same as a wrong one.
    val notASequence = bytes(EC_CMS)
    val value = notASequence.size - 72  // the block's last element, 72 bytes
    assertEquals(0x30, notASequence[value].toInt())
    notASequence[value] = 0x31
    assertThrows(SignatureException::class.java) {
      RecoverySystem.verifyPackage(signedPackage(notASequence), null, trusted(EC_CERT))
    }
    // The signer's version, INTEGER 1, as an OCTET STRING: the block itself still parses.
    val badSigner = bytes(EC_CMS)
    val signer = String(badSigner, Charsets.ISO_8859_1).lastIndexOf("\u0002\u0001\u00010")
    assertTrue(signer > badSigner.size / 2)
    badSigner[signer] = 4
    assertThrows(IOException::class.java) { RecoverySystem.verifyPackage(signedPackage(badSigner), null, trusted(EC_CERT)) }
  }

  @Test
  fun theListenersExceptionIsItsOwn() {
    val thrown = IllegalStateException("the app's")
    val e = assertThrows(IllegalStateException::class.java) {
      RecoverySystem.verifyPackage(signedPackage(bytes(RSA_CMS)), { if (it > 0) throw thrown }, trusted(RSA_CERT))
    }
    assertSame(thrown, e)
  }

  @Test
  fun rejectsAnotherCertificate() {
    assertRejected("signature doesn't match any trusted key", signedPackage(bytes(RSA_CMS)), trusted(EC_CERT))
    assertRejected("signature doesn't match any trusted key", signedPackage(bytes(EC_CMS)), trusted(RSA_CERT))
  }

  @Test
  fun checksTheCertificatesKeyUsageAndNotItsDates() {
    // As libcore: a device's clock may be years off when it takes an update.
    RecoverySystem.verifyPackage(signedPackage(bytes(EXPIRED_CMS)), null, trusted(EXPIRED_CERT))
    assertRejected("Key usage restricted: cannot be used for digital signatures", signedPackage(bytes(CA_ONLY_CMS)), trusted(CA_ONLY_CERT))
  }

  @Test
  fun rejectsAnUnsignedPackage() {
    val plain = folder.newFile().apply { writeBytes(bytes(ZIP)) }
    assertRejected("no signature in file (no footer)", plain, trusted(RSA_CERT))
  }

  private companion object {
    fun bytes(base64: String): ByteArray = Base64.decode(base64, Base64.DEFAULT)

    /** One stored entry, payload.txt, "an update\n". */
    const val ZIP = """
      UEsDBBQAAAAAAAAAIVCOOoVBCgAAAAoAAAALAAAAcGF5bG9hZC50eHRhbiB1cGRhdGUKUEsBAhQDFAAAAAAAAAAhUI46hUEKAAAACgAAAAsAAA
      AAAAAAAAAAAIABAAAAAHBheWxvYWQudHh0UEsFBgAAAAABAAEAOQAAADMAAAAAAA=="""

    const val RSA_CMS = """
      MIIEjwYJKoZIhvcNAQcCoIIEgDCCBHwCAQExDTALBglghkgBZQMEAgEwCwYJKoZIhvcNAQcBoIIC+jCCAvYwggHeoAMCAQICFBN9lhEnhpkcSY
      CezrWTUN8UEuE6MA0GCSqGSIb3DQEBCwUAMBoxGDAWBgNVBAMMD2Fwa3NpbSBPVEEgdGVzdDAgFw0yMDAxMDEwMDAwMDBaGA8yMTIwMDEwMTAw
      MDAwMFowGjEYMBYGA1UEAwwPYXBrc2ltIE9UQSB0ZXN0MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAraJ4TjtnaJkQWHPLmBmAIS
      BL3HmuUSmm+iL9cQqPjBUcwKPqWnLQJptnRY4TU6kqiQp2/xgIu99cB4+vld083o+QJUiFJPjsE65ofb5POnfCKRe/7PtoHT5G0nnAN2RwRktM
      xbm4mhNiA4Kl5Sk57L0qwNUw6LME2J6nx3M45HN50s/MRpwysZY88yvbLG3ADpozaM9/ol7L4W3rptRGNMADr0SjVX9iYf6u87oL+3jtdD84dG
      YV5Hy//IXhwlj+s127F7D/tXYUaZkVtNKac+DHO4aGzSGhP6BRXbxUBgEovUi51A15Bm/PBEcX3bcgn+BWpcJUiiN6+O+eMQeT+QIDAQABozIw
      MDAdBgNVHQ4EFgQUttnUN3uME/GyvFo/LrRyunupbAUwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0BAQsFAAOCAQEANEWmUBkQ9fg4d9YuYf
      ZMbEiSzVRT+A1ZNP6EGLGdI4Bqv8kcC7L7v29WvvQ3m3EcPCTvi62qNSvvTYthLBHp89E5JPooxjSuoBzjm9hEQmdbIxNw7GDKz24d+gl+TsY1
      j1qMicLSnf1ByZASxIaBsiiv2LlQP92rlySwIVS1CY2zd2x1UeQybKGwhsNmQixXAN1Qb5vyb5L9VJiSWSxn3ciSRVQFPxCBp+k2nthEirOO1A
      az2HzqnfZAJrOQ1ocUkqLn9bHbmD6zRDj9htjePtrV022zL5iKgrapV1fjFdQlkvN/yqBh1ie4VspgFyN/I3d7SwxkbZuT4oH0HlI3mzGCAVsw
      ggFXAgEBMDIwGjEYMBYGA1UEAwwPYXBrc2ltIE9UQSB0ZXN0AhQTfZYRJ4aZHEmAns61k1DfFBLhOjALBglghkgBZQMEAgEwDQYJKoZIhvcNAQ
      EBBQAEggEAohYZY71ikn9Lws8Jg2v8bcGc1y5RyM3uYkkQwx5G8hL6VSzF5KcqFlJLmerSU71dS8d2cd/I/U2UCXjIV3jzwuELb9/vuu+xc5ga
      kI3o+rhpImo7+FrD3fpL8CnUuNgawBMUdZEzisN5a8JEz7OPo11OUK39AkKpc1309+9bw5ryk/OU/S2tgBIM1SRlq5buoJ6mK992UbeIVBA1qG
      nAFRv7przEZrvFBQobf+rsaqfN4r//9raXiyjhhc9BDiqvxw8SwFb654lmsjEz72N7iCgeWBk5zVtFbQ1cWxvlCIvSg7D4tZeUX3ZgKI3xD/hd
      o5VZk6oI1igyNbx6bk2hnQ=="""

    const val RSA_CERT = """
      MIIC9jCCAd6gAwIBAgIUE32WESeGmRxJgJ7OtZNQ3xQS4TowDQYJKoZIhvcNAQELBQAwGjEYMBYGA1UEAwwPYXBrc2ltIE9UQSB0ZXN0MCAXDT
      IwMDEwMTAwMDAwMFoYDzIxMjAwMTAxMDAwMDAwWjAaMRgwFgYDVQQDDA9hcGtzaW0gT1RBIHRlc3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAw
      ggEKAoIBAQCtonhOO2domRBYc8uYGYAhIEvcea5RKab6Iv1xCo+MFRzAo+pactAmm2dFjhNTqSqJCnb/GAi731wHj6+V3Tzej5AlSIUk+OwTrm
      h9vk86d8IpF7/s+2gdPkbSecA3ZHBGS0zFubiaE2IDgqXlKTnsvSrA1TDoswTYnqfHczjkc3nSz8xGnDKxljzzK9ssbcAOmjNoz3+iXsvhbeum
      1EY0wAOvRKNVf2Jh/q7zugv7eO10Pzh0ZhXkfL/8heHCWP6zXbsXsP+1dhRpmRW00ppz4Mc7hobNIaE/oFFdvFQGASi9SLnUDXkGb88ERxfdty
      Cf4FalwlSKI3r4754xB5P5AgMBAAGjMjAwMB0GA1UdDgQWBBS22dQ3e4wT8bK8Wj8utHK6e6lsBTAPBgNVHRMBAf8EBTADAQH/MA0GCSqGSIb3
      DQEBCwUAA4IBAQA0RaZQGRD1+Dh31i5h9kxsSJLNVFP4DVk0/oQYsZ0jgGq/yRwLsvu/b1a+9DebcRw8JO+Lrao1K+9Ni2EsEenz0Tkk+ijGNK
      6gHOOb2ERCZ1sjE3DsYMrPbh36CX5OxjWPWoyJwtKd/UHJkBLEhoGyKK/YuVA/3auXJLAhVLUJjbN3bHVR5DJsobCGw2ZCLFcA3VBvm/Jvkv1U
      mJJZLGfdyJJFVAU/EIGn6Tae2ESKs47UBrPYfOqd9kAms5DWhxSSouf1sduYPrNEOP2G2N4+2tXTbbMvmIqCtqlXV+MV1CWS83/KoGHWJ7hWym
      AXI38jd3tLDGRtm5PigfQeUjeb"""

    const val EC_CMS = """
      MIIC/wYJKoZIhvcNAQcCoIIC8DCCAuwCAQExDTALBglghkgBZQMEAgEwCwYJKoZIhvcNAQcBoIIBdDCCAXAwggEWoAMCAQICFCVtwOCZVJsnxq
      08MchUrLpiNUmOMAoGCCqGSM49BAMCMB0xGzAZBgNVBAMMEmFwa3NpbSBPVEEgdGVzdCBFQzAgFw0yMDAxMDEwMDAwMDBaGA8yMTIwMDEwMTAw
      MDAwMFowHTEbMBkGA1UEAwwSYXBrc2ltIE9UQSB0ZXN0IEVDMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEoDSEsrCn5Go1Ub+yLZdOfb0p1P
      YKA3CCf0kyXd8Jk0sWagn+xhacsxJlsq1IWqAkkuIdfxH3uWEP/9VKfhkiNaMyMDAwHQYDVR0OBBYEFBoT3gbi6kPRyxU4IKY7RI2kh5+NMA8G
      A1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIhAPNlyQr2huhMbVGM7s81lfiYo49NIxiW9pcYaL7rcbqjAiBzLMR7eGHRPBvKtdmuPr
      /XFAOb/JHoPhp53apC+CeAQjGCAVEwggFNAgEBMDUwHTEbMBkGA1UEAwwSYXBrc2ltIE9UQSB0ZXN0IEVDAhQlbcDgmVSbJ8atPDHIVKy6YjVJ
      jjALBglghkgBZQMEAgGgga0wGAYJKoZIhvcNAQkDMQsGCSqGSIb3DQEHATAcBgkqhkiG9w0BCQUxDxcNMjYxMjIxMjEwMzQ2WjAvBgkqhkiG9w
      0BCQQxIgQgmUZxP6goYWwjLdq2lMZshnvtgzXL1V3QNHCgiM7vf+EwQgYJKoZIhvcNAQkPMTUwMzALBglghkgBZQMEASowCwYJYIZIAWUDBAEW
      MAsGCWCGSAFlAwQBAjAKBggqhkiG9w0DBzAKBggqhkjOPQQDAgRIMEYCIQCvF0c40rGYIwN/ijFcYaSJQEnHzgbtRahVHCIo62HMLwIhALLTl/
      AT0huv1AsER77ssjr8zxm02WoUx68atAjCxCjO"""

    const val EC_CERT = """
      MIIBcDCCARagAwIBAgIUJW3A4JlUmyfGrTwxyFSsumI1SY4wCgYIKoZIzj0EAwIwHTEbMBkGA1UEAwwSYXBrc2ltIE9UQSB0ZXN0IEVDMCAXDT
      IwMDEwMTAwMDAwMFoYDzIxMjAwMTAxMDAwMDAwWjAdMRswGQYDVQQDDBJhcGtzaW0gT1RBIHRlc3QgRUMwWTATBgcqhkjOPQIBBggqhkjOPQMB
      BwNCAASgNISysKfkajVRv7Itl059vSnU9goDcIJ/STJd3wmTSxZqCf7GFpyzEmWyrUhaoCSS4h1/Efe5YQ//1Up+GSI1ozIwMDAdBgNVHQ4EFg
      QUGhPeBuLqQ9HLFTggpjtEjaSHn40wDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNIADBFAiEA82XJCvaG6ExtUYzuzzWV+Jijj00jGJb2
      lxhovutxuqMCIHMsxHt4YdE8G8q12a4+v9cUA5v8keg+GnndqkL4J4BC"""

    /** EC, valid in 2010 only. */
    const val EXPIRED_CMS = """
      MIICVwYJKoZIhvcNAQcCoIICSDCCAkQCAQExDTALBglghkgBZQMEAgEwCwYJKoZIhvcNAQcBoIIBezCCAXcwggEeoAMCAQICFDYq08wMAGWLFw
      muhjK7QalnZcaEMAoGCCqGSM49BAMCMCIxIDAeBgNVBAMMF2Fwa3NpbSBPVEEgdGVzdCBleHBpcmVkMB4XDTEwMDEwMTAwMDAwMFoXDTExMDEw
      MTAwMDAwMFowIjEgMB4GA1UEAwwXYXBrc2ltIE9UQSB0ZXN0IGV4cGlyZWQwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAATC2xBk8z6dC+NBBE
      jk/asDmwX6BN7RSXwOL9aZoyZSj94Z1k8dBeGf1QTsz/l24ByIBLMkgb06UyARvKB5dVBTozIwMDAdBgNVHQ4EFgQUUZ3R+RxELl3W6DWXXqh7
      UzniAocwDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNHADBEAiAVouUSA87F1KlP8FMYavvV14+WzGZJNgphHHgFqyMYlwIgEvurZmIwn1
      8B/IJNpn7zcg5wV9HR/Wz7kLF9iB7XtlUxgaMwgaACAQEwOjAiMSAwHgYDVQQDDBdhcGtzaW0gT1RBIHRlc3QgZXhwaXJlZAIUNirTzAwAZYsX
      Ca6GMrtBqWdlxoQwCwYJYIZIAWUDBAIBMAoGCCqGSM49BAMCBEYwRAIgNTeYKdUJUiD4BYAeB+svVcnZEZbvvcCunaCkxhH4RpkCIGZFjg5Ir/
      hJPttg3xFPVpSYIcDCqe4XMTFTkL4dTljD"""

    const val EXPIRED_CERT = """
      MIIBdzCCAR6gAwIBAgIUNirTzAwAZYsXCa6GMrtBqWdlxoQwCgYIKoZIzj0EAwIwIjEgMB4GA1UEAwwXYXBrc2ltIE9UQSB0ZXN0IGV4cGlyZW
      QwHhcNMTAwMTAxMDAwMDAwWhcNMTEwMTAxMDAwMDAwWjAiMSAwHgYDVQQDDBdhcGtzaW0gT1RBIHRlc3QgZXhwaXJlZDBZMBMGByqGSM49AgEG
      CCqGSM49AwEHA0IABMLbEGTzPp0L40EESOT9qwObBfoE3tFJfA4v1pmjJlKP3hnWTx0F4Z/VBOzP+XbgHIgEsySBvTpTIBG8oHl1UFOjMjAwMB
      0GA1UdDgQWBBRRndH5HEQuXdboNZdeqHtTOeIChzAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0cAMEQCIBWi5RIDzsXUqU/wUxhq+9XX
      j5bMZkk2CmEceAWrIxiXAiAS+6tmYjCfXwH8gk2mfvNyDnBX0dH9bPuQsX2IHte2VQ=="""

    /** EC, with the key usage keyCertSign alone. */
    const val CA_ONLY_CMS = """
      MIICXAYJKoZIhvcNAQcCoIICTTCCAkkCAQExDTALBglghkgBZQMEAgEwCwYJKoZIhvcNAQcBoIIBhDCCAYAwggEmoAMCAQICFAcCptWpXRReEE
      I0q8SqjJepW63NMAoGCCqGSM49BAMCMB0xGzAZBgNVBAMMEmFwa3NpbSBPVEEgdGVzdCBDQTAgFw0yMDAxMDEwMDAwMDBaGA8yMTIwMDEwMTAw
      MDAwMFowHTEbMBkGA1UEAwwSYXBrc2ltIE9UQSB0ZXN0IENBMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEUDg2AvZo417mc4og1TAAgK68kV
      p7WskQmPJ4DNmdEROoIGXVwAst3gaHpTQFOjUfIvgl25p8iUH0vkqkA7aBgKNCMEAwHQYDVR0OBBYEFNwowVArfS7hNWNNf6fwbRTbDTBAMA8G
      A1UdEwEB/wQFMAMBAf8wDgYDVR0PAQH/BAQDAgIEMAoGCCqGSM49BAMCA0gAMEUCIBnAOYzwY/9LP2wgqvgvpvsLcsUlhNspqdev8I1Sq6z9Ai
      EAy1PVgOk0Jk1bTaHgOGVaMn6bzHNmy/z/vCEJctZ2n6ExgZ8wgZwCAQEwNTAdMRswGQYDVQQDDBJhcGtzaW0gT1RBIHRlc3QgQ0ECFAcCptWp
      XRReEEI0q8SqjJepW63NMAsGCWCGSAFlAwQCATAKBggqhkjOPQQDAgRHMEUCIQC5kB9PtN4oDCBi9jCt22a6yALTZ5SAd3ln+WvFkBfcRQIgPC
      oRJrANe34jaZysGGOEpeFJM6n7sxkoHtyvLF99EQQ="""

    const val CA_ONLY_CERT = """
      MIIBgDCCASagAwIBAgIUBwKm1aldFF4QQjSrxKqMl6lbrc0wCgYIKoZIzj0EAwIwHTEbMBkGA1UEAwwSYXBrc2ltIE9UQSB0ZXN0IENBMCAXDT
      IwMDEwMTAwMDAwMFoYDzIxMjAwMTAxMDAwMDAwWjAdMRswGQYDVQQDDBJhcGtzaW0gT1RBIHRlc3QgQ0EwWTATBgcqhkjOPQIBBggqhkjOPQMB
      BwNCAARQODYC9mjjXuZziiDVMACArryRWntayRCY8ngM2Z0RE6ggZdXACy3eBoelNAU6NR8i+CXbmnyJQfS+SqQDtoGAo0IwQDAdBgNVHQ4EFg
      QU3CjBUCt9LuE1Y01/p/BtFNsNMEAwDwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCAgQwCgYIKoZIzj0EAwIDSAAwRQIgGcA5jPBj/0s/
      bCCq+C+m+wtyxSWE2ymp16/wjVKrrP0CIQDLU9WA6TQmTVtNoeA4ZVoyfpvMc2bL/P+8IQly1nafoQ=="""
  }
}
