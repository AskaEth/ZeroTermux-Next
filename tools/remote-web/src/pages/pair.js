// Pairing page: the six-digit code flow. Errors use the same human wording
// as the phone — never the internal error kind.

import { h } from "../ui.js";
import { icon } from "../icons.js";
import { t, tp } from "../i18n.js";
import { store } from "../store.js";
import { navigate } from "../router.js";

export function pairPage(mount) {
  const view = document.getElementById("view");
  const input = h("input", {
    class: "field-input zt-pair-code-input",
    type: "text",
    inputmode: "numeric",
    autocomplete: "one-time-code",
    maxlength: "6",
    placeholder: "••••••",
    attrs: { "aria-label": t("web_pair_code") },
  });
  const errorEl = h("p", { class: "zt-pair-error", attrs: { role: "alert" } });
  const submit = h("button", { class: "button button-primary zt-pair-submit", type: "submit" }, t("web_pair_submit"));
  let attemptsLeft = null;

  function showError(message) {
    errorEl.textContent = message;
  }

  const form = h("form", { class: "zt-pair-form" },
    h("span", { class: "zt-mark" }, icon("ic_launcher_foreground", "")),
    h("h1", { class: "zt-pair-title", text: t("web_pair_title") }),
    h("p", { class: "zt-pair-lead", text: t("web_pair_lead") }),
    h("label", { class: "field" },
      h("span", { class: "field-label-text", text: t("web_pair_code") }),
      input),
    h("p", { class: "zt-pair-hint", text: t("web_pair_hint") }),
    errorEl,
    submit);

  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    const code = input.value.replace(/\D/g, "");
    if (code.length !== 6) {
      showError(t("web_pair_failed"));
      return;
    }
    submit.disabled = true;
    errorEl.textContent = "";
    try {
      const result = await store.backend.pair(code);
      store.browser = result?.browser ?? null;
      store.paired = true;
      navigate("/environments", { replace: true });
    } catch (error) {
      submit.disabled = false;
      const kind = error?.kind;
      if (kind === "pairing.wrong_code") {
        attemptsLeft = error?.detail?.attemptsLeft ?? error?.attemptsLeft;
        showError(attemptsLeft != null
          ? tp("web_pair_wrong_code", attemptsLeft, attemptsLeft)
          : t("web_pair_wrong_code_locked"));
      } else if (kind === "pairing.expired") {
        showError(t("web_pair_expired"));
      } else if (kind === "pairing.unavailable") {
        showError(t("web_pair_unavailable"));
      } else if (kind === "pairing.already_paired") {
        showError(t("web_pair_already_paired"));
      } else {
        showError(t("web_pair_failed"));
      }
    }
  });

  input.addEventListener("input", () => {
    input.value = input.value.replace(/\D/g, "").slice(0, 6);
  });

  view.replaceChildren(h("div", { class: "zt-pair-shell" }, form));
  input.focus();
}
