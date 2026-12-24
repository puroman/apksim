package dev.apksim;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.management.ObjectName;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;

/**
 * An {@link Instrumentation} for test code that mocks inline (MockK, Mockito's inline mock maker): they get one from
 * Byte Buddy's {@code ByteBuddyAgent.install()}, which looks first for {@code net.bytebuddy.agent.Installer} in the JVM's
 * system class loader. apksim's own copy of that class ({@link net.bytebuddy.agent.Installer}, ahead of the APK's on the
 * class path) asks {@link #instrumentation()}, which loads this class as a Java agent in the running JVM, the first time
 * only, through the {@code JVMTI.agent_load} diagnostic command. A device does it with ART's JVMTI (mockk-android,
 * dexmaker); here Byte Buddy's own way failed: it attaches from an external {@code java} process, whose attacher class
 * Byte Buddy writes from the APK's (a translated class, without stack map frames, which that JVM refused with a
 * VerifyError), and attaching in-process needs {@code -Djdk.attach.allowAttachSelf} and the {@code jdk.attach} module (the
 * Linux image's JRE has none). The diagnostic command needs neither, nor a socket or a signal.
 *
 * <p>Retransformed classes need stack map frames: the JVM verifies the new version of any class, the boot loader's too,
 * whatever {@code -XX:-BytecodeVerificationRemote} says, and translated classes have none ({@code ClassTranslator} writes none,
 * and apksim's JVM does not verify them as they load). Neither has the advice a mocking library inlines into them, which
 * Byte Buddy copies from the library's own classes, translated too. So the agent is loaded twice: the first
 * Instrumentation goes to Byte Buddy, and the second's only transformer, {@link Frames}, computes the frames of what the
 * first's made. The JVM calls retransforming agents in the order they were loaded, so it sees the final class.
 */
public final class JvmAgent {
  private static final String FRAMES = "frames";

  /** The Instrumentation Byte Buddy gets. */
  private static volatile Instrumentation inst;
  private static volatile boolean framesLoaded;
  private static boolean tried;
  private static Path jar;

  private JvmAgent() {}

  /** The agent's Instrumentation: loads the agent the first time; null when the JVM refused (logged once). */
  public static Instrumentation instrumentation() {
    Instrumentation i = inst;
    if (i != null) return i;
    synchronized (JvmAgent.class) {
      if (inst != null || tried) return inst;
      tried = true;
      long t0 = System.nanoTime();
      if (load("") && inst != null && loadFrames() && Boolean.getBoolean("apksim.agentLog")) {
        System.err.printf("[apksim] Java agent loaded in %d ms%n", (System.nanoTime() - t0) / 1_000_000);
      }
      return inst;
    }
  }

  /** Loads the agent for {@link Frames} once, after the one whose Instrumentation transforms. */
  private static synchronized boolean loadFrames() {
    return framesLoaded || load(FRAMES) && framesLoaded;
  }

  private static synchronized boolean load(String args) {
    try {
      if (jar == null) jar = agentJar();
      // Quoted: the JVM joins the arguments and splits them at spaces, and a Mac's state is in "Application Support".
      String path = '"' + jar.toString() + '"';
      String[] command = args.isEmpty() ? new String[] {path} : new String[] {path, args};
      Object out = ManagementFactory.getPlatformMBeanServer().invoke(
          new ObjectName("com.sun.management:type=DiagnosticCommand"), "jvmtiAgentLoad",
          new Object[] {command}, new String[] {String[].class.getName()});
      if (args.isEmpty() ? inst != null : framesLoaded) return true;
      System.err.println("[apksim] Java agent not loaded: " + String.valueOf(out).strip());
    } catch (Exception | LinkageError e) {
      System.err.println("[apksim] Java agent not loaded: " + e);
    }
    return false;
  }

  /** A jar of only a manifest that names this class (on the class path already) as the agent. */
  private static Path agentJar() throws IOException {
    Path dir = Path.of(System.getProperty("java.io.tmpdir"));
    Files.createDirectories(dir);
    Path jar = Files.createTempFile(dir, "apksim-agent", ".jar");
    Manifest m = new Manifest();
    Attributes a = m.getMainAttributes();
    a.put(Attributes.Name.MANIFEST_VERSION, "1.0");
    a.putValue("Agent-Class", JvmAgent.class.getName());
    a.putValue("Can-Redefine-Classes", "true");
    a.putValue("Can-Retransform-Classes", "true");
    try (OutputStream o = Files.newOutputStream(jar); JarOutputStream j = new JarOutputStream(o, m)) {
      // nothing but the manifest
    }
    jar.toFile().deleteOnExit();
    return jar;
  }

  /** Called by the JVM as the agent loads (the diagnostic command waits for it). */
  public static void agentmain(String args, Instrumentation i) {
    if (FRAMES.equals(args)) {
      i.addTransformer(new Frames(), true);
      framesLoaded = true;
    } else if (inst == null) {
      inst = i;
    }
  }

  /**
   * An Instrumentation an agent jar of Byte Buddy's got (that jar's Installer is apksim's: the system loader finds it
   * first), should Byte Buddy have attached by itself: frames are computed after it too.
   */
  public static void adopt(Instrumentation i) {
    synchronized (JvmAgent.class) {
      if (inst == null) inst = i;
      tried = true;
    }
    loadFrames();
  }

  /**
   * Computes the stack map frames of a class as it is retransformed or redefined, after every other agent's
   * transformer. The boot loader's classes too: MockK's object mocks retransform java.lang.Object, and the JVM verifies
   * every redefined class. New classes and versions before 50 (which have none) are left alone.
   */
  static final class Frames implements ClassFileTransformer {
    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] bytes) {
      if (redefined == null || bytes.length < 8 || (((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff)) < 50) {
        return null;
      }
      try {
        ClassReader r = new ClassReader(bytes);
        ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
          @Override
          protected String getCommonSuperClass(String a, String b) {
            return commonSuperClass(loader, a, b);
          }
        };
        r.accept(w, ClassReader.SKIP_FRAMES);
        return w.toByteArray();
      } catch (Throwable t) {
        System.err.println("[apksim] could not compute stack map frames for " + name + " as it is retransformed: " + t);
        return null;
      }
    }

    /** ASM's rule, with the class's own loader (ASM's default asks the one that loaded ASM) and no initialization. */
    static String commonSuperClass(ClassLoader loader, String a, String b) {
      Class<?> c;
      Class<?> d;
      try {
        c = Class.forName(a.replace('/', '.'), false, loader);
        d = Class.forName(b.replace('/', '.'), false, loader);
      } catch (Throwable t) {
        return "java/lang/Object";
      }
      if (c.isAssignableFrom(d)) return a;
      if (d.isAssignableFrom(c)) return b;
      if (c.isInterface() || d.isInterface()) return "java/lang/Object";
      do {
        c = c.getSuperclass();
      } while (!c.isAssignableFrom(d));
      return c.getName().replace('.', '/');
    }
  }
}
