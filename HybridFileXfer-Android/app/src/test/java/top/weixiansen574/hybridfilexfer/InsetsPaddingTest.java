package top.weixiansen574.hybridfilexfer;

import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;

public class InsetsPaddingTest {
    private static int[] values(InsetsPadding p) {
        return new int[] {p.left, p.top, p.right, p.bottom};
    }

    @Test public void portraitRedispatchAndLandscapeCutoutKeepOriginalSpacing() {
        InsetsPadding original = new InsetsPadding(8, 24, 16, 12);
        assertArrayEquals(new int[] {8, 54, 16, 36}, values(original.withInsets(0, 30, 0, 24, 0)));
        assertArrayEquals(new int[] {8, 54, 16, 36}, values(original.withInsets(0, 30, 0, 24, 0)));
        assertArrayEquals(new int[] {56, 24, 40, 12}, values(original.withInsets(48, 0, 24, 0, 0)));
        assertArrayEquals(new int[] {8, 24, 16, 12}, values(original.withInsets(0, 0, 0, 0, 0)));
    }

    @Test public void keyboardUsesUnionWithNavigationAndResetsWhenHidden() {
        InsetsPadding original = new InsetsPadding(2, 4, 6, 8);
        assertArrayEquals(new int[] {2, 34, 6, 308}, values(original.withInsets(0, 30, 0, 24, 300)));
        assertArrayEquals(new int[] {2, 34, 6, 32}, values(original.withInsets(0, 30, 0, 24, 0)));
        assertArrayEquals(new int[] {2, 34, 6, 32}, values(original.withInsets(0, 30, 0, 24, 16)));
    }
}
