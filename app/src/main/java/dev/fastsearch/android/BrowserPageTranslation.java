package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.content.Context;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.SparseArray;
import android.view.translation.TranslationCapability;
import android.view.translation.TranslationContext;
import android.view.translation.TranslationManager;
import android.view.translation.TranslationRequest;
import android.view.translation.TranslationRequestValue;
import android.view.translation.TranslationResponse;
import android.view.translation.TranslationResponseValue;
import android.view.translation.TranslationSpec;
import android.view.translation.Translator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Uses only the installed Android system provider and its on-device language pairs. */
@androidx.annotation.RequiresApi(31)
final class BrowserPageTranslation {
    private static final int FORMAT = TranslationSpec.DATA_FORMAT_TEXT;
    private static final long TIMEOUT_MS = 30_000;

    static final class Pair {
        private final TranslationSpec source;
        private final TranslationSpec target;
        final Locale from;
        final Locale to;

        Pair(TranslationSpec source, TranslationSpec target) {
            this.source = source;
            this.target = target;
            from = source.getLocale().toLocale();
            to = target.getLocale().toLocale();
        }
    }

    /** Runs in the browser worker. No page text is needed for capability discovery. */
    static List<Pair> installed(Context context) {
        TranslationManager manager = context.getSystemService(TranslationManager.class);
        if (manager == null) return Collections.emptyList();
        List<Pair> pairs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            for (TranslationCapability capability : manager.getOnDeviceTranslationCapabilities(FORMAT, FORMAT)) {
                if (capability.getState() != TranslationCapability.STATE_ON_DEVICE) continue;
                TranslationSpec source = capability.getSourceSpec(), target = capability.getTargetSpec();
                if (source.getDataFormat() != FORMAT || target.getDataFormat() != FORMAT) continue;
                Pair pair = new Pair(source, target);
                if (!knownLanguage(pair.from) || !knownLanguage(pair.to) || pair.from.equals(pair.to)) continue;
                if (seen.add(pair.from.toLanguageTag() + ">" + pair.to.toLanguageTag())) pairs.add(pair);
            }
        } catch (RuntimeException unavailable) { return Collections.emptyList(); }
        return pairs;
    }

    private static boolean knownLanguage(Locale locale) {
        String language = locale.getLanguage();
        return !language.isEmpty() && !"und".equals(language) && !"mul".equals(language);
    }

    /** Main-thread lifetime bound to one browser dialog and one explicitly approved snapshot. */
    static final class Session implements AutoCloseable {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final CancellationSignal cancellation = new CancellationSignal();
        private final Runnable timeout = () -> finish(null);
        private Translator translator;
        private Consumer<String> callback;
        private boolean started;
        private boolean closed;

        void start(Context context, Pair pair, BrowserPageTranslationText text,
                BooleanSupplier current, Consumer<String> result) {
            if (started || closed) throw new IllegalStateException("Translation session already used");
            started = true;
            callback = result;
            TranslationManager manager = context.getSystemService(TranslationManager.class);
            if (manager == null || !current.getAsBoolean() || text.pieces.isEmpty()) {
                finish(null);
                return;
            }
            main.postDelayed(timeout, TIMEOUT_MS);
            // A late platform callback must not keep the reader, original text, or Activity alive.
            List<TranslationRequestValue> values = new ArrayList<>();
            for (String piece : text.pieces) values.add(TranslationRequestValue.forText(piece));
            pending = new Request(text, current, new TranslationRequest.Builder()
                    .setFlags(TranslationRequest.FLAG_TRANSLATION_RESULT)
                    .setTranslationRequestValues(values).build());
            try {
                TranslationContext language = new TranslationContext.Builder(pair.source, pair.target).build();
                manager.createOnDeviceTranslator(language, main::post, this::ready);
            } catch (RuntimeException unavailable) {
                finish(null);
            }
        }

        private Request pending;

        private void ready(Translator available) {
            if (closed) {
                destroy(available);
                return;
            }
            translator = available;
            if (available == null || !pending.current.getAsBoolean()) {
                finish(null);
                return;
            }
            try {
                available.translate(pending.values, cancellation, main::post, this::receive);
            } catch (RuntimeException unavailable) {
                finish(null);
            }
        }

        private void receive(TranslationResponse response) {
            if (closed) return;
            if (!pending.current.getAsBoolean() || response == null
                    || response.getTranslationStatus() != TranslationResponse.TRANSLATION_STATUS_SUCCESS) {
                finish(null);
                return;
            }
            if (!response.isFinalResponse()) return;
            SparseArray<TranslationResponseValue> values = response.getTranslationResponseValues();
            List<String> translated = new ArrayList<>();
            for (int index = 0; index < pending.original.pieces.size(); index++) {
                TranslationResponseValue value = values.get(index);
                if (value == null || value.getStatusCode() != TranslationResponseValue.STATUS_SUCCESS
                        || value.getText() == null || value.getText().length() > BrowserPageTranslationText.MAX_OUTPUT) {
                    finish(null);
                    return;
                }
                translated.add(value.getText().toString());
            }
            finish(pending.original.assemble(translated));
        }

        private void finish(String result) {
            if (closed) return;
            Consumer<String> notify = callback;
            close();
            notify.accept(result);
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            callback = null;
            pending = null;
            main.removeCallbacks(timeout);
            try { cancellation.cancel(); }
            catch (RuntimeException unavailable) { /* The system service has gone away. */ }
            destroy(translator);
            translator = null;
        }

        private static void destroy(Translator translator) {
            if (translator == null) return;
            try { translator.destroy(); }
            catch (RuntimeException unavailable) { /* The system service has gone away. */ }
        }
    }

    private static final class Request {
        final BrowserPageTranslationText original;
        final BooleanSupplier current;
        final TranslationRequest values;

        Request(BrowserPageTranslationText original, BooleanSupplier current, TranslationRequest values) {
            this.original = original;
            this.current = current;
            this.values = values;
        }
    }

    private BrowserPageTranslation() {}
}
