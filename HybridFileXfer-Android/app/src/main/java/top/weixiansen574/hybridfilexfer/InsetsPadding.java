package top.weixiansen574.hybridfilexfer;

/** Immutable original padding: every dispatch replaces the inset contribution. */
final class InsetsPadding {
    final int left;
    final int top;
    final int right;
    final int bottom;

    InsetsPadding(int left, int top, int right, int bottom) {
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
    }

    InsetsPadding withInsets(int left, int top, int right, int bottom, int imeBottom) {
        return new InsetsPadding(this.left + left, this.top + top, this.right + right,
                this.bottom + Math.max(bottom, imeBottom));
    }
}
