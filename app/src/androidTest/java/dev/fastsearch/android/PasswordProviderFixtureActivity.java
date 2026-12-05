package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** Dedicated synthetic-host receiver, never a generic browser. Never opens a network connection. */
public final class PasswordProviderFixtureActivity extends Activity {
    static final String TARGET = "com.callcraftstudio.anything.passwordhandoffqa.fresh";
    static final String PROVIDER = TARGET + ".test";
    static final String LABEL = "Anything Offline Provider Fixture";
    static final String ORIGIN = "https://password-provider-fixture.example.org/";
    static final String CANARY_NAME = "offline-provider-uid-isolation.canary";
    static final String READY = "OFFLINE_PROVIDER_ORIGIN_ONLY_PRIVATE_CANARY";
    private Path canary;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!PROVIDER.equals(getPackageName())) { finish(); return; }
        TextView result = new TextView(this);
        result.setPadding(20, 20, 20, 20);
        try {
            Intent inbound = getIntent();
            Bundle extras = inbound.getExtras();
            int grants = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
            if (!Intent.ACTION_VIEW.equals(inbound.getAction()) || !inbound.hasCategory(Intent.CATEGORY_BROWSABLE)
                    || !ORIGIN.equals(inbound.getDataString()) || !PROVIDER.equals(inbound.getPackage())
                    || inbound.getClipData() != null || inbound.getSelector() != null || inbound.getType() != null
                    || (inbound.getFlags() & grants) != 0 || extras == null || extras.size() != 1
                    || !extras.containsKey(BrowserExternalLink.CUSTOM_TAB_SESSION)
                    || extras.getBinder(BrowserExternalLink.CUSTOM_TAB_SESSION) != null)
                throw new IOException("Origin-only intent contract failed");
            byte[] dummy = new byte[16];
            new SecureRandom().nextBytes(dummy);
            Path path = getNoBackupFilesDir().toPath().resolve(CANARY_NAME);
            Files.write(path, dummy, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            canary = path;
            if (!MessageDigest.isEqual(dummy, Files.readAllBytes(canary)))
                throw new IOException("Fixture private canary cannot be read by its owner");
            result.setText(READY);
        } catch (Exception failure) {
            result.setText("OFFLINE_PROVIDER_FIXTURE_FAIL " + failure.getClass().getSimpleName());
        }
        setContentView(result);
    }

    @Override protected void onDestroy() {
        if (canary != null) {
            try { Files.deleteIfExists(canary); }
            catch (IOException ignored) { /* exact disposable fixture package only */ }
        }
        super.onDestroy();
    }

}
