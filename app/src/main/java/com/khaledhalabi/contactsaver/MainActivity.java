package com.khaledhalabi.contactsaver;

import android.Manifest;
import android.app.Activity;
import android.content.ContentProviderOperation;
import android.content.OperationApplicationException;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;
import android.provider.ContactsContract;
import android.telephony.PhoneNumberUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int CONTACT_PERMISSION_REQUEST = 41;
    private static final String PREFIX = "Car - ";
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private Button startButton;
    private TextView statusView;
    private TextView countView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF087F5B);
        getWindow().setNavigationBarColor(0xFF087F5B);
        setContentView(createContentView());
    }

    @Override
    protected void onDestroy() {
        executor.shutdown();
        super.onDestroy();
    }

    private View createContentView() {
        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        content.setPadding(dp(24), dp(40), dp(24), dp(24));
        scrollView.addView(content);

        TextView title = new TextView(this);
        title.setText(R.string.title);
        title.setTextSize(26);
        title.setTextColor(0xFF173B32);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        content.addView(title, matchWrap());

        TextView description = new TextView(this);
        description.setText(R.string.description);
        description.setTextSize(17);
        description.setTextColor(0xFF40534D);
        description.setGravity(Gravity.CENTER);
        description.setPadding(0, dp(18), 0, 0);
        content.addView(description, matchWrap());

        TextView note = new TextView(this);
        note.setText(R.string.whatsapp_note);
        note.setTextSize(15);
        note.setTextColor(0xFF586B65);
        note.setGravity(Gravity.CENTER);
        note.setPadding(dp(14), dp(16), dp(14), dp(16));
        LinearLayout.LayoutParams noteParams = matchWrap();
        noteParams.topMargin = dp(18);
        note.setBackgroundColor(0xFFE7EFEB);
        content.addView(note, noteParams);

        startButton = new Button(this);
        startButton.setText(R.string.start_button);
        startButton.setTextSize(18);
        startButton.setAllCaps(false);
        startButton.setTextColor(0xFFFFFFFF);
        startButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF087F5B));
        startButton.setOnClickListener(view -> requestAccessOrSave());
        LinearLayout.LayoutParams buttonParams = matchWrap();
        buttonParams.topMargin = dp(30);
        content.addView(startButton, buttonParams);

        statusView = new TextView(this);
        statusView.setText(R.string.ready_status);
        statusView.setTextSize(16);
        statusView.setTextColor(0xFF40534D);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, dp(24), 0, 0);
        content.addView(statusView, matchWrap());

        countView = new TextView(this);
        countView.setText(getString(R.string.saved_count, 0));
        countView.setTextSize(18);
        countView.setTextColor(0xFF087F5B);
        countView.setGravity(Gravity.CENTER);
        countView.setTypeface(null, android.graphics.Typeface.BOLD);
        countView.setPadding(0, dp(12), 0, 0);
        content.addView(countView, matchWrap());

        return scrollView;
    }

    private void requestAccessOrSave() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED)) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.WRITE_CONTACTS
            }, CONTACT_PERMISSION_REQUEST);
            return;
        }
        saveContacts();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != CONTACT_PERMISSION_REQUEST) {
            return;
        }
        boolean granted = grantResults.length == 2;
        for (int result : grantResults) {
            granted &= result == PackageManager.PERMISSION_GRANTED;
        }
        if (granted) {
            saveContacts();
        } else {
            statusView.setText(R.string.permission_denied);
        }
    }

    private void saveContacts() {
        startButton.setEnabled(false);
        statusView.setText(R.string.scanning_status);
        executor.execute(() -> {
            try {
                int saved = saveAvailableNumbers();
                runOnUiThread(() -> showResult(saved));
            } catch (SaveFailure failure) {
                runOnUiThread(() -> {
                    countView.setText(getString(R.string.saved_count, failure.savedCount));
                    statusView.setText(getString(R.string.partial_failure, failure.savedCount));
                    startButton.setEnabled(true);
                });
            } catch (SecurityException | IllegalStateException failure) {
                runOnUiThread(() -> {
                    statusView.setText(R.string.save_failed);
                    startButton.setEnabled(true);
                });
            }
        });
    }

    private int saveAvailableNumbers() throws SaveFailure {
        Uri phoneUri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI;
        String[] projection = {
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
        };
        Map<String, String> namesByNumber = new LinkedHashMap<>();
        Set<String> alreadyPrefixedNumbers = new HashSet<>();

        try (Cursor cursor = getContentResolver().query(
                phoneUri, projection, null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (cursor == null) {
                throw new IllegalStateException("Contacts query returned no cursor");
            }
            int nameIndex = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
            int numberIndex = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.NUMBER);
            while (cursor.moveToNext()) {
                String name = cursor.getString(nameIndex);
                String number = cursor.getString(numberIndex);
                String normalized = normalize(number);
                if (normalized.isEmpty()) {
                    continue;
                }
                String displayName = name == null ? "" : name.trim();
                if (displayName.startsWith(PREFIX)) {
                    alreadyPrefixedNumbers.add(normalized);
                } else if (!namesByNumber.containsKey(normalized)) {
                    namesByNumber.put(normalized, displayName);
                }
            }
        }

        List<ContactNumber> candidates = new ArrayList<>();
        for (Map.Entry<String, String> entry : namesByNumber.entrySet()) {
            if (!alreadyPrefixedNumbers.contains(entry.getKey())) {
                String name = entry.getValue().isEmpty() ? "جهة اتصال" : entry.getValue();
                candidates.add(new ContactNumber(name, entry.getKey()));
            }
        }

        int saved = 0;
        for (ContactNumber candidate : candidates) {
            try {
                addPhoneContact(candidate);
                saved++;
            } catch (RemoteException | OperationApplicationException failure) {
                throw new SaveFailure(saved, failure);
            }
        }
        return saved;
    }

    private void addPhoneContact(ContactNumber contact)
            throws RemoteException, OperationApplicationException {
        ArrayList<ContentProviderOperation> operations = new ArrayList<>(3);
        operations.add(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build());
        operations.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
                        PREFIX + contact.name)
                .build());
        operations.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, contact.number)
                .withValue(ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                .build());
        getContentResolver().applyBatch(ContactsContract.AUTHORITY, operations);
    }

    private String normalize(String number) {
        if (number == null) {
            return "";
        }
        String normalized = PhoneNumberUtils.normalizeNumber(number);
        return normalized == null ? "" : normalized;
    }

    private void showResult(int saved) {
        countView.setText(getString(R.string.saved_count, saved));
        statusView.setText(saved == 0 ? R.string.empty_result : R.string.ready_status);
        startButton.setEnabled(true);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class ContactNumber {
        final String name;
        final String number;

        ContactNumber(String name, String number) {
            this.name = name;
            this.number = number;
        }
    }

    private static final class SaveFailure extends Exception {
        final int savedCount;

        SaveFailure(int savedCount, Exception cause) {
            super(cause);
            this.savedCount = savedCount;
        }
    }
}
