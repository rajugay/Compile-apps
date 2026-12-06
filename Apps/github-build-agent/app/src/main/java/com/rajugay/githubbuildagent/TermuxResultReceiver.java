package com.rajugay.githubbuildagent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * Receives RUN_COMMAND results from Termux through the PendingIntent that
 * Anti Gem attaches to every command. Works even if the UI process was
 * restarted while Termux was still running the script.
 */
public class TermuxResultReceiver extends BroadcastReceiver {

    static final String ACTION = "com.rajugay.githubbuildagent.TERMUX_RESULT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getStringExtra("job_action");
        if (action == null) action = "";
        Bundle b = intent.getBundleExtra("result");
        if (b == null) {
            TermuxManager.deliver(context, action, -1, "", "",
                    1, "Termux returned no result bundle");
            return;
        }
        int exit = b.getInt("exitCode", -1);
        String out = b.getString("stdout", "");
        String err = b.getString("stderr", "");
        int errCode = b.getInt("err", 0);
        String errMsg = b.getString("errmsg", "");
        TermuxManager.deliver(context, action, exit, out, err, errCode, errMsg);
    }
}
