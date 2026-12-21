package top.weixiansen574.hybridfilexfer;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

/** Handles the remaining insets after AppCompat's action bar, or all insets without one. */
final class EdgeToEdgeInsets {
    private EdgeToEdgeInsets() { }

    static void install(Activity activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.getWindow(), false);
        activity.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        ViewGroup content = activity.findViewById(android.R.id.content);
        View root = content.getChildAt(0);
        if (root == null || root.getTag(R.id.hfx_original_insets_padding) != null) return;
        InsetsPadding original = new InsetsPadding(root.getPaddingLeft(), root.getPaddingTop(),
                root.getPaddingRight(), root.getPaddingBottom());
        root.setTag(R.id.hfx_original_insets_padding, original);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, windowInsets) -> {
            Insets safe = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            InsetsPadding padding = original.withInsets(safe.left, safe.top, safe.right, safe.bottom, ime.bottom);
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
            // This root owns these insets. Children must not apply the same bars/IME again.
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(root);
    }
}
