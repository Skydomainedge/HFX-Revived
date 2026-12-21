package top.weixiansen574.hybridfilexfer;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class UiTaskDiagnosticsTest {
    @Test public void diagnosticNeverIncludesPrivateMessageCauseStackOrUnknownOperation() {
        Exception error = new java.io.IOException("hfx://pair?token=secret /private/file",
                new IllegalStateException("remote secret"));
        assertEquals("operation=ui-task exception=IOException", UiTaskDiagnostics.describe("/private/file", error));
        assertEquals("operation=qr-submit exception=IOException", UiTaskDiagnostics.describe("qr-submit", error));
    }

    @Test public void diagnosticDistinguishesOperationAndRejectionWithoutChangingFailure() {
        Exception error = new java.util.concurrent.RejectedExecutionException("private details");
        assertEquals("operation=main-start exception=RejectedExecutionException",
                UiTaskDiagnostics.describe("main-start", error));
        assertEquals("private details", error.getMessage());
        assertEquals("operation=io-open-read exception=RejectedExecutionException",
                UiTaskDiagnostics.describe("io-open-read", error));
    }

    @Test public void rejectionHidesExecutorDetailsWhileOriginalOperationMessageIsPreserved() {
        Exception rejected = new java.util.concurrent.RejectedExecutionException("executor state");
        assertEquals("Retry", UiTaskDiagnostics.displayMessage(rejected, "Retry"));
        assertEquals("Retry", UiTaskDiagnostics.displayMessage(new InterruptedException(), "Retry"));
        assertEquals("original operation failure", UiTaskDiagnostics.displayMessage(
                new java.io.IOException("original operation failure"), "Retry"));
    }
}
