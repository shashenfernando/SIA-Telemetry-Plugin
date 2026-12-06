package siatelemetryplugin.ui;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import siatelemetryplugin.service.OlbiModels;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Renders the 16 OLBI questionnaire items exactly as provided by SIA-Core,
 * in {@code itemNumber} order, each with a validated 1–4 response. This
 * plugin never invents question wording or computes exhaustion/disengagement
 * scores locally — submission sends only the raw 1–4 answers; scoring is
 * performed exclusively by SIA-Core (see {@code OlbiService#submitAssessment}).
 */
public final class OlbiQuestionnaireDialog extends DialogWrapper {

    private final List<OlbiModels.QuestionnaireItem> items;
    private final List<ButtonGroup> answerGroups = new ArrayList<>();
    private final List<JRadioButton[]> answerButtons = new ArrayList<>();

    public OlbiQuestionnaireDialog(@Nullable Project project, @NotNull List<OlbiModels.QuestionnaireItem> items) {
        super(project, false);
        this.items = items;
        setTitle("OLBI Wellbeing Check-In (Experimental)");
        setOKButtonText("Submit");
        setCancelButtonText("Cancel");
        init();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(JBUI.Borders.empty(10));

        JBLabel disclaimer = new JBLabel("<html><body style='width: 420px; color: gray; font-size: 10px;'>" +
                "Experimental, research-only check-in. Responses are scored by SIA-Core only; this plugin " +
                "performs no local scoring and does not display a clinical diagnosis." +
                "</body></html>");
        disclaimer.setBorder(JBUI.Borders.emptyBottom(10));
        panel.add(disclaimer);

        for (OlbiModels.QuestionnaireItem item : items) {
            JPanel row = new JPanel(new BorderLayout());
            row.setBorder(JBUI.Borders.empty(6, 0));
            JBLabel label = new JBLabel("<html><body style='width: 420px;'>" + (item.itemNumber()) + ". "
                    + (item.text() != null ? escape(item.text()) : "") + "</body></html>");
            row.add(label, BorderLayout.NORTH);

            JPanel options = new JPanel(new FlowLayout(FlowLayout.LEFT));
            ButtonGroup group = new ButtonGroup();
            JRadioButton[] buttons = new JRadioButton[4];
            for (int value = 1; value <= 4; value++) {
                JRadioButton button = new JRadioButton(String.valueOf(value));
                group.add(button);
                options.add(button);
                buttons[value - 1] = button;
            }
            row.add(options, BorderLayout.CENTER);

            answerGroups.add(group);
            answerButtons.add(buttons);
            panel.add(row);
        }

        JBScrollPane scrollPane = new JBScrollPane(panel);
        scrollPane.setPreferredSize(new Dimension(480, 500));
        return scrollPane;
    }

    private static String escape(@NotNull String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    @Override
    protected void doOKAction() {
        List<Integer> responses = collectResponses();
        if (responses == null) {
            com.intellij.openapi.ui.Messages.showWarningDialog(
                    "Please answer all " + items.size() + " questions before submitting.", "Incomplete Responses");
            return;
        }
        this.responses = responses;
        super.doOKAction();
    }

    private List<Integer> responses;

    /** Returns the exactly-16 1–4 answers in item order, or {@code null} if any are unanswered. */
    @Nullable
    private List<Integer> collectResponses() {
        List<Integer> result = new ArrayList<>();
        for (JRadioButton[] buttons : answerButtons) {
            int selected = -1;
            for (int i = 0; i < buttons.length; i++) {
                if (buttons[i].isSelected()) {
                    selected = i + 1;
                    break;
                }
            }
            if (selected == -1) return null;
            result.add(selected);
        }
        return result;
    }

    /** Non-null only after the dialog was accepted via {@link #showAndGet()} returning {@code true}. */
    @Nullable
    public List<Integer> getResponses() {
        return responses;
    }
}
