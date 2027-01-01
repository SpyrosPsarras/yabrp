package com.google.android.apps.maps;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/** Shows and logs each link that it gets, as "yabrpMaps: view <link>", and "yabrpMaps: launch" when it is only opened. */
public class Catch extends Activity {
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        show(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        show(intent);
    }

    private void show(Intent intent) {
        String what = intent.getData() != null ? "view " + intent.getData() : "launch";
        Log.i("yabrpMaps", what);
        TextView text = new TextView(this);
        text.setText("Stand-in for Google Maps (tools/walks)\n\n" + what);
        text.setTextSize(18);
        text.setPadding(32, 96, 32, 32);
        setContentView(text);
    }
}
