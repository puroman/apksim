package dev.apksim.credentials;

import android.app.Activity;
import android.content.ComponentName;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import android.os.SystemClock;
import android.util.Log;
import android.widget.TextView;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.exceptions.ClearCredentialException;
import androidx.credentials.exceptions.CreateCredentialException;
import androidx.credentials.exceptions.GetCredentialException;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asks Credential Manager for everything an app can, through the framework's class and through androidx's, and logs one
 * line per case after four seconds: what came back, and on which executor, or "no answer".
 */
public class MainActivity extends Activity {
  private static final String TAG = "credfixture";
  private static final String PASSWORD = "android.credentials.TYPE_PASSWORD_CREDENTIAL";

  private final ExecutorService answers = Executors.newSingleThreadExecutor(r -> new Thread(r, "answers"));
  private final Map<String, CompletableFuture<String>> cases = new LinkedHashMap<>();
  private android.credentials.CredentialManager framework;
  private androidx.credentials.CredentialManager jetpack;

  private interface Case {
    void run(CompletableFuture<String> out) throws Exception;
  }

  private void add(String name, Case body) {
    CompletableFuture<String> out = new CompletableFuture<>();
    cases.put(name, out);
    try {
      body.run(out);
    } catch (Throwable e) {
      out.complete("threw " + e.getClass().getSimpleName());
    }
  }

  private static String on() {
    return " on " + (Thread.currentThread().getName().equals("answers") ? "its executor" : "another thread");
  }

  private static <R, E extends Throwable> OutcomeReceiver<R, E> outcome(CompletableFuture<String> out) {
    return new OutcomeReceiver<R, E>() {
      @Override public void onResult(R r) { out.complete("result" + on()); }
      @Override public void onError(E e) { out.complete(say(e) + on()); }
    };
  }

  private static <R, E extends Throwable> CredentialManagerCallback<R, E> callback(CompletableFuture<String> out) {
    return new CredentialManagerCallback<R, E>() {
      @Override public void onResult(R r) { out.complete("result" + on()); }
      @Override public void onError(E e) { out.complete(say(e) + on()); }
    };
  }

  private static String say(Throwable e) {
    String type = "";
    if (e instanceof android.credentials.GetCredentialException g) type = g.getType();
    else if (e instanceof android.credentials.CreateCredentialException c) type = c.getType();
    else if (e instanceof android.credentials.ClearCredentialStateException c) type = c.getType();
    else if (e instanceof GetCredentialException || e instanceof CreateCredentialException || e instanceof ClearCredentialException) {
      type = e.getClass().getSimpleName();
    }
    return "error " + type.substring(type.lastIndexOf('.') + 1) + " (" + e.getMessage() + ")";
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    setContentView(new TextView(this));
    framework = getSystemService(android.credentials.CredentialManager.class);
    jetpack = androidx.credentials.CredentialManager.create(this);
    frameworkCases();
    androidxCases();
    new Thread(this::report).start();
  }

  private void report() {
    SystemClock.sleep(4000);
    Log.i(TAG, "manager: " + (framework != null) + ", feature: " + getPackageManager().hasSystemFeature("android.software.credentials"));
    cases.forEach((name, out) -> Log.i(TAG, name + ": " + out.getNow("no answer")));
    Log.i(TAG, "done");
  }

  private static android.credentials.GetCredentialRequest.Builder getRequest() {
    return new android.credentials.GetCredentialRequest.Builder(new Bundle())
        .addCredentialOption(new android.credentials.CredentialOption.Builder(PASSWORD, new Bundle(), new Bundle()).build());
  }

  private static android.credentials.CreateCredentialRequest.Builder createRequest() {
    return new android.credentials.CreateCredentialRequest.Builder(PASSWORD, new Bundle(), new Bundle());
  }

  private void frameworkCases() {
    android.credentials.GetCredentialRequest get = getRequest().build();
    android.credentials.CreateCredentialRequest create = createRequest().build();
    android.credentials.ClearCredentialStateRequest clear = new android.credentials.ClearCredentialStateRequest(new Bundle());
    add("framework get", out -> framework.getCredential(this, get, null, answers, outcome(out)));
    add("framework create", out -> framework.createCredential(this, create, null, answers, outcome(out)));
    add("framework clear", out -> framework.clearCredentialState(clear, null, answers, outcome(out)));
    add("framework prepare", out -> framework.prepareGetCredential(get, null, answers, outcome(out)));
    add("framework get, prepared", out -> framework.prepareGetCredential(get, null, answers, new OutcomeReceiver<>() {
      @Override public void onResult(android.credentials.PrepareGetCredentialResponse r) {
        framework.getCredential(MainActivity.this, r.getPendingGetCredentialHandle(), null, answers, outcome(out));
      }
      @Override public void onError(android.credentials.GetCredentialException e) { out.complete("prepare: " + say(e)); }
    }));
    add("prepared, has a password", out -> framework.prepareGetCredential(get, null, answers, new OutcomeReceiver<>() {
      @Override public void onResult(android.credentials.PrepareGetCredentialResponse r) {
        try {
          out.complete("" + r.hasCredentialResults(PASSWORD));
        } catch (SecurityException e) {
          out.complete("threw SecurityException");
        }
      }
      @Override public void onError(android.credentials.GetCredentialException e) { out.complete("prepare: " + say(e)); }
    }));

    CancellationSignal cancelled = new CancellationSignal();
    cancelled.cancel();
    add("cancelled before, get", out -> framework.getCredential(this, get, cancelled, answers, outcome(out)));
    add("cancelled before, create", out -> framework.createCredential(this, create, cancelled, answers, outcome(out)));
    add("cancelled before, clear", out -> framework.clearCredentialState(clear, cancelled, answers, outcome(out)));
    add("cancelled before, prepare", out -> framework.prepareGetCredential(get, cancelled, answers, outcome(out)));
    add("cancelled after, get", out -> {
      CancellationSignal later = new CancellationSignal();
      framework.getCredential(this, get, later, answers, outcome(out));
      later.cancel();
    });

    // An executor that runs its task at once shows which thread the system answers on.
    Thread caller = Thread.currentThread();
    Executor direct = Runnable::run;
    add("direct executor, get", out -> framework.getCredential(this, get, null, direct, new OutcomeReceiver<>() {
      private void tell() { out.complete(Thread.currentThread() == caller ? "on the caller's thread" : "on another thread"); }
      @Override public void onResult(android.credentials.GetCredentialResponse r) { tell(); }
      @Override public void onError(android.credentials.GetCredentialException e) { tell(); }
    }));

    // CREDENTIAL_MANAGER_SET_ORIGIN and CREDENTIAL_MANAGER_SET_ALLOWED_PROVIDERS, which this app does not have.
    add("origin, get", out -> framework.getCredential(this, getRequest().setOrigin("https://example.com").build(), null, answers, outcome(out)));
    add("origin, prepare", out -> framework.prepareGetCredential(getRequest().setOrigin("https://example.com").build(), null, answers, outcome(out)));
    add("origin, create", out -> framework.createCredential(this, createRequest().setOrigin("https://example.com").build(), null, answers, outcome(out)));
    add("allowed providers, get", out -> framework.getCredential(this,
        new android.credentials.GetCredentialRequest.Builder(new Bundle()).addCredentialOption(
            new android.credentials.CredentialOption.Builder(PASSWORD, new Bundle(), new Bundle())
                .addAllowedProvider(new ComponentName("com.example", "com.example.Provider")).build()).build(),
        null, answers, outcome(out)));
    add("own provider enabled", out -> out.complete("" + framework.isEnabledCredentialProviderService(new ComponentName(this, "Provider"))));
    add("another app's provider enabled", out -> out.complete("" + framework.isEnabledCredentialProviderService(new ComponentName("com.example", "Provider"))));
  }

  private void androidxCases() {
    androidx.credentials.GetCredentialRequest password = new androidx.credentials.GetCredentialRequest.Builder()
        .addCredentialOption(new androidx.credentials.GetPasswordOption()).build();
    androidx.credentials.GetCredentialRequest google = new androidx.credentials.GetCredentialRequest.Builder()
        .addCredentialOption(new GetSignInWithGoogleOption.Builder("0.apps.googleusercontent.com").build()).build();
    add("androidx get password", out -> jetpack.getCredentialAsync(this, password, null, answers, callback(out)));
    add("androidx get Google", out -> jetpack.getCredentialAsync(this, google, null, answers, callback(out)));
    add("androidx create password", out -> jetpack.createCredentialAsync(this,
        new androidx.credentials.CreatePasswordRequest("someone", "not-a-password"), null, answers, callback(out)));
    add("androidx prepare", out -> jetpack.prepareGetCredentialAsync(password, null, answers, callback(out)));
    add("androidx clear", out -> jetpack.clearCredentialStateAsync(
        new androidx.credentials.ClearCredentialStateRequest(), null, answers, callback(out)));
    // This one goes to the provider library, never to the system.
    add("androidx clear restore", out -> jetpack.clearCredentialStateAsync(new androidx.credentials.ClearCredentialStateRequest(
        androidx.credentials.ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL), null, answers, callback(out)));
    CancellationSignal cancelled = new CancellationSignal();
    cancelled.cancel();
    add("androidx cancelled before, get", out -> jetpack.getCredentialAsync(this, password, cancelled, answers, callback(out)));
  }
}
