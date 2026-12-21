package dev.apksim;

import android.app.ActivityThread;
import android.app.Application;
import android.net.InetAddresses;
import android.provider.Settings;
import android.util.Log;
import com.android.internal.org.bouncycastle.asn1.ASN1ObjectIdentifier;
import com.android.internal.org.bouncycastle.cert.X509CertificateHolder;
import com.android.internal.org.bouncycastle.cms.CMSException;
import com.android.internal.org.bouncycastle.cms.CMSSignedData;
import com.android.internal.org.bouncycastle.cms.CMSSignerDigestMismatchException;
import com.android.internal.org.bouncycastle.cms.CMSTypedData;
import com.android.internal.org.bouncycastle.cms.SignerInformation;
import com.android.internal.org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import com.android.internal.org.bouncycastle.operator.OperatorCreationException;
import java.io.ByteArrayInputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.security.SignatureException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;

/**
 * Stand-ins for the JDK-internal classes that framework code calls. On a device the framework and libcore's
 * {@code sun.*} classes are one boot class path; here they are the JDK's, in packages java.base does not export (or
 * with members libcore added, or gone), so a call threw IllegalAccessError. {@link FrameworkFlattener} rewrites the
 * framework's references to the classes in its {@code JDK_INTERNALS} to the ones here, which have the members the
 * framework uses, written on public API; so are members libcore added to public classes ({@code JDK_MEMBERS}), to the
 * static methods. It fails the build at a reference nobody has looked at.
 * docs/internals/robolectric-overrides.md "Stand-ins for the JDK classes the framework calls".
 */
public final class JdkInternals {
  private JdkInternals() {}

  /**
   * {@code java.text.DateFormat.is24Hour}, a field libcore added: the user's 12 or 24-hour setting, null for the
   * locale's own. ActivityThread sets it from this setting as a process starts and when it changes.
   */
  public static Boolean is24Hour() {
    Application app = ActivityThread.currentApplication();
    String setting = app == null ? null : Settings.System.getString(app.getContentResolver(), Settings.System.TIME_12_24);
    return setting == null ? null : (Boolean) setting.equals("24");
  }

  /** {@code InetAddress.getAllByNameOnNet}: every network is the Mac's, so the one lookup there is (NetResolver's). */
  public static InetAddress[] getAllByNameOnNet(String host, int netId) throws UnknownHostException {
    return InetAddress.getAllByName(host);
  }

  public static InetAddress getByNameOnNet(String host, int netId) throws UnknownHostException {
    return InetAddress.getByName(host);
  }

  /** {@code InetAddress.parseNumericAddress}: the address written out, never looked up (ShadowSimInetAddressUtils); none is the loopback one. */
  public static InetAddress parseNumericAddress(String address) {
    return address == null || address.isEmpty() ? InetAddresses.parseNumericAddress("::1") : InetAddresses.parseNumericAddress(address);
  }

  /** {@code DatagramSocket.getFileDescriptor$}: the JDK does not give it out, so one that is no open file. */
  public static FileDescriptor getFileDescriptor(DatagramSocket socket) {
    return new FileDescriptor();
  }

  /** {@code ByteBuffer.setAccessible}: MediaCodec makes a buffer the app has given back throw. Here it stays usable. */
  public static void setAccessible(ByteBuffer buffer, boolean accessible) {}

  /** {@code System.logI} and {@code logW}: libcore's way to logcat. */
  public static void logI(String message) {
    Log.i("System", message);
  }

  public static void logI(String message, Throwable e) {
    Log.i("System", message, e);
  }

  public static void logW(String message) {
    Log.w("System", message);
  }

  /** {@code sun.security.pkcs.PKCS7} as RecoverySystem.verifyPackage uses it: a signed-data block, detached. */
  public static final class PKCS7 {
    private final CMSSignedData block;
    private final X509Certificate[] certificates;
    private final int signers;

    /** Reads one block; what follows it in the stream is left (a package's signature is followed by its footer). */
    public PKCS7(InputStream in) throws IOException {
      try {
        block = new CMSSignedData(in);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<X509Certificate> all = new ArrayList<>();
        for (X509CertificateHolder holder : block.getCertificates().getMatches(null)) all.add(certificate(factory, holder));
        certificates = all.toArray(new X509Certificate[0]);
        signers = block.getSignerInfos().size();  // parsed only when asked for, so a malformed one throws here
      } catch (CMSException | CertificateException | RuntimeException e) {
        throw new IOException("Error parsing PKCS7 block", e);
      }
    }

    private static X509Certificate certificate(CertificateFactory factory, X509CertificateHolder holder)
        throws CertificateException, IOException {
      return (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(holder.getEncoded()));
    }

    public X509Certificate[] getCertificates() {
      return certificates.clone();
    }

    public SignerInfo[] getSignerInfos() {
      SignerInfo[] infos = new SignerInfo[signers];
      for (int i = 0; i < signers; i++) infos[i] = new SignerInfo(i);
      return infos;
    }

    /**
     * {@code info} if it signs {@code content} with the key of the block's certificate it names, null if it does not:
     * libcore's contract, and its two checks of the certificate. Whether that certificate is trusted, or still valid,
     * is the caller's question there too.
     */
    public SignerInfo verify(SignerInfo info, InputStream content) throws NoSuchAlgorithmException, SignatureException {
      Content signed = new Content(content);
      try {
        // The content comes with the call, and a SignerInformation has it from the block it was read from.
        SignerInformation signer = new ArrayList<>(
            new CMSSignedData(signed, block.toASN1Structure()).getSignerInfos().getSigners()).get(info.index);
        X509Certificate certificate = null;
        for (X509Certificate c : certificates) {
          if (signer.getSID().match(new X509CertificateHolder(c.getEncoded()))) {
            certificate = c;
            break;
          }
        }
        if (certificate == null) return null;
        if (certificate.hasUnsupportedCriticalExtension()) {
          throw new SignatureException("Certificate has unsupported critical extension(s)");
        }
        boolean[] usage = certificate.getKeyUsage();
        if (usage != null && !usage[0] && !usage[1]) {  // neither digitalSignature nor nonRepudiation
          throw new SignatureException("Key usage restricted: cannot be used for digital signatures");
        }
        // Built from the key, not the certificate: with that, Bouncy Castle checks the dates as well.
        return signer.verify(new JcaSimpleSignerInfoVerifierBuilder().build(certificate.getPublicKey())) ? info : null;
      } catch (CMSSignerDigestMismatchException e) {
        return null;
      } catch (OperatorCreationException e) {
        throw new NoSuchAlgorithmException(e);
      } catch (CMSException | CertificateException | IOException e) {
        throw new SignatureException("Error verifying signature", e);
      } catch (RuntimeException e) {
        // Bouncy Castle's for a signature value the provider cannot read (an ECDSA one that is no DER sequence, an RSA one
        // of the wrong length), and its ASN.1 parser's. What the caller's stream threw is the caller's: RecoverySystem
        // tells the app's progress listener from there.
        if (e == signed.thrown) throw e;
        throw new SignatureException("Error verifying signature", e);
      }
    }
  }

  /** {@code sun.security.pkcs.SignerInfo}: which of its block's signers. */
  public static final class SignerInfo {
    private final int index;

    private SignerInfo(int index) {
      this.index = index;
    }
  }

  /** A stream as the content of a block, read as it is digested: a package is larger than the heap. */
  private static final class Content implements CMSTypedData {
    private final InputStream in;
    RuntimeException thrown;

    Content(InputStream in) {
      this.in = in;
    }

    @Override
    public ASN1ObjectIdentifier getContentType() {
      return new ASN1ObjectIdentifier("1.2.840.113549.1.7.1");  // data
    }

    @Override
    public void write(OutputStream out) throws IOException {
      byte[] buffer = new byte[16384];
      while (true) {
        int n;
        try {
          n = in.read(buffer);
        } catch (RuntimeException e) {
          thrown = e;
          throw e;
        }
        if (n < 0) return;
        out.write(buffer, 0, n);
      }
    }

    @Override
    public Object getContent() {
      return in;
    }
  }

  /** {@code sun.util.locale.provider.CalendarDataUtility}: the method libcore added, for LocaleData. */
  public static final class CalendarDataUtility {
    private CalendarDataUtility() {}

    /** The first day of the week the locale's tag asks for ({@code -u-fw-mon}), else the locale's own. */
    public static int retrieveFirstDayOfWeek(Locale locale, int ofLocale) {
      String asked = locale.getUnicodeLocaleType("fw");
      if (asked == null) return ofLocale;
      return switch (asked.toLowerCase(Locale.ROOT)) {
        case "sun" -> Calendar.SUNDAY;
        case "mon" -> Calendar.MONDAY;
        case "tue" -> Calendar.TUESDAY;
        case "wed" -> Calendar.WEDNESDAY;
        case "thu" -> Calendar.THURSDAY;
        case "fri" -> Calendar.FRIDAY;
        case "sat" -> Calendar.SATURDAY;
        default -> ofLocale;
      };
    }
  }

  /** {@code sun.util.locale.LanguageTag}: the case BCP 47 gives a language and a region, for SimpleDateFormatData. */
  public static final class LanguageTag {
    private LanguageTag() {}

    public static String canonicalizeLanguage(String s) {
      return s.toLowerCase(Locale.ROOT);
    }

    public static String canonicalizeRegion(String s) {
      return s.toUpperCase(Locale.ROOT);
    }
  }

  /** {@code sun.misc.CompoundEnumeration}, gone from the JDK: several enumerations as one, for BaseDexClassLoader. */
  public static final class CompoundEnumeration<E> implements Enumeration<E> {
    private final Enumeration<E>[] parts;
    private int at;

    public CompoundEnumeration(Enumeration<E>[] parts) {
      this.parts = parts;
    }

    @Override
    public boolean hasMoreElements() {
      // A part is null where a shared library's loader failed to answer.
      while (at < parts.length && (parts[at] == null || !parts[at].hasMoreElements())) at++;
      return at < parts.length;
    }

    @Override
    public E nextElement() {
      if (!hasMoreElements()) throw new NoSuchElementException();
      return parts[at].nextElement();
    }
  }
}
