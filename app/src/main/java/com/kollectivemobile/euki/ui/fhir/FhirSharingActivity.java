package com.kollectivemobile.euki.ui.fhir;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.kollectivemobile.euki.App;
import com.kollectivemobile.euki.R;
import com.kollectivemobile.euki.fhir.FhirBundleBuilder;
import com.kollectivemobile.euki.fhir.FhirSampleData;
import com.kollectivemobile.euki.fhir.QrEncoder;
import com.kollectivemobile.euki.fhir.SmartHealthLink;
import com.kollectivemobile.euki.manager.CalendarManager;
import com.kollectivemobile.euki.model.database.entity.CalendarItem;
import com.kollectivemobile.euki.networking.EukiCallback;
import com.kollectivemobile.euki.networking.ServerError;
import com.kollectivemobile.euki.ui.common.BaseActivity;
import com.kollectivemobile.euki.ui.common.Dialogs;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.inject.Inject;

/**
 * Settings surface for the Period Tracking MVP FHIR share. It loads optional demo data, builds a
 * FHIR Bundle from the user's real Euki records, mints an encrypted SMART Health Link, and presents
 * it as a scannable QR plus copy / share / take-down actions. All encryption happens on-device; the
 * host only receives ciphertext.
 */
public class FhirSharingActivity extends BaseActivity {
    @Inject
    CalendarManager mCalendarManager;

    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final SimpleDateFormat mExpiryFormat = new SimpleDateFormat("MMM d, yyyy h:mm a", Locale.US);

    private View mResultContainer;
    private ImageView mQrImage;
    private TextView mLinkText;
    private TextView mPolicyText;

    private String mViewerUrl;
    private String mRevokeAuth;

    public static Intent makeIntent(Context context) {
        return new Intent(context, FhirSharingActivity.class);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ((App) getApplication()).getAppComponent().inject(this);
        setContentView(R.layout.activity_fhir_sharing);
        updateToolbar(getString(R.string.fhir_share_title), true);

        mResultContainer = findViewById(R.id.ll_result);
        mQrImage = findViewById(R.id.iv_qr);
        mLinkText = findViewById(R.id.tv_link);
        mPolicyText = findViewById(R.id.tv_policy);

        findViewById(R.id.b_load_demo).setOnClickListener(v -> confirmLoadDemo());
        findViewById(R.id.b_create_link).setOnClickListener(v -> createLink());
        findViewById(R.id.b_copy).setOnClickListener(v -> copyLink());
        findViewById(R.id.b_share).setOnClickListener(v -> shareLink());
        findViewById(R.id.b_revoke).setOnClickListener(v -> confirmRevoke());
    }

    @Override
    protected void onDestroy() {
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    // --- Demo data ---------------------------------------------------------------------------

    private void confirmLoadDemo() {
        Dialogs.createSimpleDialog(this, null, getString(R.string.fhir_demo_confirm),
                getString(R.string.ok), true, (dialog, which) -> loadDemo()).show();
    }

    private void loadDemo() {
        showProgressDialog();
        mExecutor.execute(() -> {
            try {
                for (CalendarItem item : FhirSampleData.build()) {
                    mCalendarManager.saveItem(item, NOOP);
                }
                runOnUiThread(() -> {
                    dismissProgressDialog();
                    toast(getString(R.string.fhir_demo_loaded));
                });
            } catch (Exception e) {
                reportError(e);
            }
        });
    }

    // --- Build + share -----------------------------------------------------------------------

    private void createLink() {
        showProgressDialog();
        mExecutor.execute(() -> {
            try {
                List<CalendarItem> days = loadStoredDays();
                if (days.isEmpty()) {
                    runOnUiThread(() -> {
                        dismissProgressDialog();
                        Dialogs.createSimpleDialog(this, getString(R.string.fhir_error_title),
                                getString(R.string.fhir_no_data), null).show();
                    });
                    return;
                }

                String bundleJson = FhirBundleBuilder.build(days, appVersion(), new Date());
                SmartHealthLink.Result result = SmartHealthLink.create(bundleJson, System.currentTimeMillis());
                runOnUiThread(() -> {
                    dismissProgressDialog();
                    showResult(result);
                });
            } catch (Exception e) {
                reportError(e);
            }
        });
    }

    private List<CalendarItem> loadStoredDays() {
        final List<CalendarItem> days = new ArrayList<>();
        mCalendarManager.getCalendarItems(new EukiCallback<Map<String, CalendarItem>>() {
            @Override
            public void onSuccess(Map<String, CalendarItem> items) {
                days.addAll(FhirBundleBuilder.toDayList(items));
            }

            @Override
            public void onError(ServerError serverError) {
            }
        });
        return days;
    }

    private void showResult(SmartHealthLink.Result result) {
        mViewerUrl = result.viewerUrl;
        mRevokeAuth = result.auth;

        try {
            Bitmap qr = QrEncoder.encode(result.viewerUrl, 600);
            mQrImage.setImageBitmap(qr);
        } catch (Exception e) {
            mQrImage.setImageBitmap(null);
        }

        mLinkText.setText(shortenForDisplay(result.viewerUrl));
        mPolicyText.setText(policyText(result));
        mResultContainer.setVisibility(View.VISIBLE);
    }

    private String policyText(SmartHealthLink.Result result) {
        String expires = mExpiryFormat.format(new Date(result.expiresAt * 1000L));
        return "Encrypted on this device. The host stores only ciphertext.\n"
                + "Auto-expires " + expires + " · up to " + result.maxUses + " opens.";
    }

    private void copyLink() {
        if (mViewerUrl == null) {
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("SMART Health Link", mViewerUrl));
            toast(getString(R.string.fhir_copied));
        }
    }

    private void shareLink() {
        if (mViewerUrl == null) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, mViewerUrl);
        startActivity(Intent.createChooser(intent, getString(R.string.fhir_share_link)));
    }

    // --- Take down ---------------------------------------------------------------------------

    private void confirmRevoke() {
        if (mRevokeAuth == null) {
            return;
        }
        Dialogs.createSimpleDialog(this, null, getString(R.string.fhir_revoke),
                getString(R.string.ok), true, (dialog, which) -> revoke()).show();
    }

    private void revoke() {
        final String auth = mRevokeAuth;
        if (auth == null) {
            return;
        }
        showProgressDialog();
        mExecutor.execute(() -> {
            try {
                SmartHealthLink.revoke(auth);
                runOnUiThread(() -> {
                    dismissProgressDialog();
                    mRevokeAuth = null;
                    mViewerUrl = null;
                    mResultContainer.setVisibility(View.GONE);
                    toast(getString(R.string.fhir_revoked));
                });
            } catch (Exception e) {
                reportError(e);
            }
        });
    }

    // --- Helpers -----------------------------------------------------------------------------

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void reportError(Exception e) {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        runOnUiThread(() -> {
            dismissProgressDialog();
            Dialogs.createSimpleDialog(this, getString(R.string.fhir_error_title), message, null).show();
        });
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return null;
        }
    }

    private String shortenForDisplay(String viewerUrl) {
        int hash = viewerUrl.indexOf("#shlink:/");
        String base = hash >= 0 ? viewerUrl.substring(0, hash) : viewerUrl;
        return base.replaceFirst("^https?://", "") + "#shlink:/…";
    }

    private static final EukiCallback<Boolean> NOOP = new EukiCallback<Boolean>() {
        @Override
        public void onSuccess(Boolean value) {
        }

        @Override
        public void onError(ServerError serverError) {
        }
    };
}
