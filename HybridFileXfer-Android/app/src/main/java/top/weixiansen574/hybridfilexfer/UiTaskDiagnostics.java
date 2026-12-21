package top.weixiansen574.hybridfilexfer;

import android.util.Log;

/** Operation and exception type only: no remote messages, paths, tokens or QR contents. */
public final class UiTaskDiagnostics {
    private UiTaskDiagnostics() { }

    public static void failure(String operation, Throwable failure) {
        Log.w("HfxUiTask", describe(operation, failure));
    }

    static String displayMessage(Exception failure, String unavailableMessage) {
        return failure instanceof java.util.concurrent.RejectedExecutionException
                || failure instanceof InterruptedException ? unavailableMessage : failure.getMessage();
    }

    static String describe(String operation, Throwable failure) {
        String safeOperation;
        switch (operation) {
            case "main-snapshot": case "main-refresh": case "main-start": case "main-stop":
            case "qr-camera": case "qr-submit": case "binding-register": case "binding-unregister":
            case "transfer-snapshot": case "transfer-start": case "bookmark-put":
            case "fs-list": case "fs-mkdir": case "legacy-task":
            case "io-open-read": case "io-open-write": case "io-open-existing":
                safeOperation = operation; break;
            default: safeOperation = "ui-task";
        }
        return "operation=" + safeOperation + " exception=" + failure.getClass().getSimpleName();
    }
}
