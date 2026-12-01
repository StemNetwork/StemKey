package org.stem.wallet;

import androidx.compose.ui.autofill.AutofillManager;

final class RecordingAutofill extends AutofillManager {
    int commits;
    int cancels;

    @Override
    public void commit() {
        commits++;
    }

    @Override
    public void cancel() {
        cancels++;
    }
}
