// SSH connect flow — mirrors ssh/SshAuthFlow.kt as a request/response state
// machine over backend.sshConnect(hostId, input): each call advances one step
// (host-key trust → auth method → questions → connected). FIDO2/security-key
// steps never appear on the web, matching the phone's web omissions.

import {
  h, appIcon, centeredList, textButton, textInput, field, choiceRow,
} from "../ui.js";
import { t, facts } from "../i18n.js";
import { store } from "../store.js";
import { supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import { mountPage, sshHostIcon, sshEndpoint, loggedFallback } from "./common.js";

const backend = () => store.backend;

export function sshConnectPage(params) {
  const hostId = params.hostId;
  return mountPage(async () => {
    const b = backend();
    if (!supports(b, "ssh/connect")) {
      const err = new Error(t("err_unsupported"));
      err.kind = "unsupported";
      throw err;
    }
    const hosts = await b.listSshHosts();
    const host = hosts.find((x) => x.id === hostId);
    if (!host) {
      const err = new Error(t("ssh_host_missing"));
      err.kind = "not_found";
      throw err;
    }
    setTopbarTitle(host.name || sshEndpoint(host));
    setTopbarActions(null);
    renderShell();
    return connectView(host);
  });
}

function connectView(host) {
  const page = h("div", { class: "zt-page zt-connect" });
  const card = h("div", { class: "zt-connect-card" });
  page.append(centeredList([card], "zt-connect-list"));

  let state = { status: "connecting" };
  let keys = [];
  let chosenKeyId = null;

  const step = async (input = {}) => {
    card.classList.add("is-busy");
    try {
      state = await backend().sshConnect(host.id, input);
    } catch (error) {
      state = { status: "failed", failure: error?.kind ?? "connect" };
      if (error?.kind === "unsupported") state.failureMessage = t("err_unsupported");
    }
    card.classList.remove("is-busy");
    render();
  };

  function render() {
    card.replaceChildren();
    switch (state.status) {
      case "connecting":
        card.append(
          h("div", { class: "zt-connect-head" }, sshHostIcon(host, { size: 56 }),
            h("div", { class: "zt-connect-title" },
              h("strong", { text: host.name || sshEndpoint(host) }),
              h("span", { class: "zt-env-row-meta zt-mono", text: sshEndpoint(host) }))),
          h("div", { class: "zt-connect-status" }, h("span", { class: "zt-spinner" }), h("span", { text: t("ssh_connecting") })));
        break;

      case "hostkey": {
        const key = state.key ?? {};
        card.append(
          h("div", { class: "zt-connect-head" }, appIcon("ic_key", "zt-icon is-large"),
            h("div", { class: "zt-connect-title" },
              h("strong", { text: state.changed ? t("ssh_host_key_changed") : t("ssh_host_key_new") }),
              h("span", { class: "zt-env-row-meta", text: state.changed ? t("ssh_host_key_changed_body") : t("ssh_host_key_new_body") }))),
          h("div", { class: "zt-connect-facts" },
            fact(t("ssh_hostkey_algorithm"), key.algorithm ?? "—"),
            fact(t("ssh_fingerprint"), key.fingerprint ?? "—")),
          // Same buttons as the phone: a changed key reads "Don't connect" / "Trust new key".
          h("div", { class: "zt-connect-actions" },
            textButton(t(state.changed ? "ssh_host_key_dont_connect" : "cancel"), () => step({ cancel: true }), { tone: "muted" }),
            textButton(t(state.changed ? "ssh_host_key_replace" : "ssh_host_key_trust"), () => step({ trustHostKey: true }), { tone: state.changed ? "danger" : "primary" })));
        break;
      }

      case "auth":
        renderAuth();
        break;

      case "questions":
        renderQuestions();
        break;

      case "connected": {
        const key = state.session?.sessionKey ?? state.session?.key;
        card.append(
          h("div", { class: "zt-connect-status is-ok" }, appIcon("ic_check"), h("span", { text: t("ssh_connected") })));
        if (key != null) {
          setTimeout(() => navigate(`/terminal/${encodeURIComponent(key)}?from=home`), 350);
        }
        break;
      }

      case "failed":
        card.append(
          h("div", { class: "zt-connect-head" }, appIcon("ic_info", "zt-icon is-large"),
            h("div", { class: "zt-connect-title" },
              h("strong", { text: t("ssh_auth_failed") }),
              h("span", { class: "zt-env-row-meta", text: state.failureMessage ?? failureText(state.failure) }))),
          h("div", { class: "zt-connect-actions" },
            textButton(t("cancel"), () => navigate("/environments"), { tone: "muted" }),
            textButton(t("retry"), () => step({}), { tone: "primary" })));
        break;

      case "timedout":
        card.append(
          h("div", { class: "zt-connect-head" }, appIcon("ic_info", "zt-icon is-large"),
            h("div", { class: "zt-connect-title" },
              h("strong", { text: t("ssh_timed_out") }),
              h("span", { class: "zt-env-row-meta", text: t("ssh_auth_ended_body") }))),
          h("div", { class: "zt-connect-actions" },
            textButton(t("cancel"), () => navigate("/environments"), { tone: "muted" }),
            textButton(t("retry"), () => step({}), { tone: "primary" })));
        break;

      case "canceled":
        navigate("/environments", { replace: true });
        break;

      default:
        card.append(h("div", { class: "zt-connect-status" }, h("span", { text: String(state.status ?? "…") })));
    }
  }

  function fact(label, value) {
    return h("div", { class: "zt-info-row" },
      h("span", { class: "zt-info-label", text: label }),
      h("span", { class: "zt-info-value zt-mono", text: value }));
  }

  // The phone's failure sentences; like the phone, a failure without a kind reads as
  // "could not connect". A kind this page does not know is a contract mismatch.
  function failureText(kind) {
    if (kind == null) return t("ssh_auth_failed_connect");
    const map = {
      auth_failed: "ssh_auth_failed_auth",
      hostkey_refused: "ssh_auth_failed_hostkey",
      permission_denied: "err_permission_denied",
      connect: "ssh_auth_failed_connect",
      session: "ssh_auth_failed_session",
    };
    const key = map[String(kind).toLowerCase()];
    if (!key) throw new Error(`unknown SSH failure: ${kind}`);
    return t(key);
  }

  async function ensureKeys() {
    if (keys.length) return;
    keys = await backend().listSshKeys().catch(loggedFallback([]));
    chosenKeyId = keys[0]?.id ?? null;
  }

  function renderAuth() {
    const methods = state.methods ?? ["password"];
    const prompt = state.prompt ?? {};
    const wrong = state.wrongSecret === true;
    const body = h("div", { class: "zt-connect-auth" });

    body.append(
      h("div", { class: "zt-connect-head" }, appIcon("ic_key", "zt-icon is-large"),
        h("div", { class: "zt-connect-title" },
          h("strong", { text: authTitle(state.step) }),
          h("span", { class: "zt-env-row-meta", text: authBody(state.step, prompt) }))));

    // The phone names what was wrong for each kind of secret.
    if (wrong) {
      const wrongKey = state.step === "passphrase" ? "ssh_passphrase_wrong" : "ssh_password_wrong";
      body.append(h("p", { class: "zt-pair-error", text: t(wrongKey) }));
    }

    if (state.step === "password" || state.step === "passphrase") {
      const input = textInput({
        type: "password",
        attrs: { autocomplete: "off" },
      });
      input.classList.add("zt-connect-input");
      const submit = () => {
        const secret = input.value;
        if (!secret) return;
        step({ secret });
      };
      input.addEventListener("keydown", (e) => { if (e.key === "Enter") submit(); });
      body.append(
        field({ label: t(state.step === "password" ? "ssh_auth_password" : "ssh_passphrase_label") }, input),
        h("div", { class: "zt-connect-actions" },
          textButton(t("cancel"), () => step({ cancel: true }), { tone: "muted" }),
          textButton(t("ssh_sign_in"), submit, { tone: "primary" })));
      setTimeout(() => input.focus(), 0);
    } else if (methods.includes("key") && state.step !== "password") {
      // Key auth offered without a secret prompt: pick the stored key.
      ensureKeys().then(render);
      const picker = h("div", { class: "zt-connect-keys" });
      for (const key of keys) {
        picker.append(choiceRow({
          label: key.name,
          supporting: `${key.type}${key.hasPassphrase ? ` · ${t("ssh_key_has_passphrase")}` : ""}`,
          selected: key.id === chosenKeyId,
          onClick: () => { chosenKeyId = key.id; render(); },
        }));
      }
      body.append(picker,
        h("div", { class: "zt-connect-actions" },
          textButton(t("cancel"), () => step({ cancel: true }), { tone: "muted" }),
          textButton(t("ssh_sign_in"), () => step({ method: "key", keyId: chosenKeyId }), { tone: "primary", disabled: !chosenKeyId })));
    } else {
      body.append(h("div", { class: "zt-connect-actions" },
        textButton(t("cancel"), () => step({ cancel: true }), { tone: "muted" }),
        textButton(t("ssh_sign_in"), () => step({}), { tone: "primary" })));
    }

    // Skip-secret escape hatch the phone offers on auth steps.
    if (["password", "passphrase"].includes(state.step)) {
      body.append(h("div", { class: "zt-connect-actions is-secondary" },
        textButton(t("ssh_change_method"), () => step({ skipSecret: true }), { tone: "muted" })));
    }
    card.append(body);
  }

  function authTitle(stepName) {
    // Titles the phone's sign-in dialog uses; security keys have no real implementation yet.
    const map = {
      password: "ssh_auth_password",
      passphrase: "ssh_passphrase_prompt",
      connectkey: "ssh_auth_key",
      signingin: "ssh_signing_in",
      questions: "ssh_questions_title",
    };
    const key = map[String(stepName ?? "signingin").toLowerCase()];
    if (!key) throw new Error(`unknown SSH sign-in step: ${stepName}`);
    return t(key);
  }

  // Same sentence the phone shows under the title for each step.
  function authBody(stepName, prompt) {
    switch (String(stepName ?? "").toLowerCase()) {
      case "password": return t("ssh_password_body", prompt.user ?? "");
      case "passphrase": return t("ssh_passphrase_body", keys.find((k) => k.id === chosenKeyId)?.name ?? "");
      case "questions": return t("ssh_auth_questions_body");
      default: return facts(prompt.user, prompt.host);
    }
  }

  function renderQuestions() {
    const questions = state.questions ?? state.prompt?.questions ?? [];
    const inputs = questions.map((q) => {
      const input = textInput({ placeholder: q.prompt ?? q.label ?? "", attrs: { autocomplete: "off" } });
      input.dataset.question = q.id ?? q.prompt ?? "";
      return field({ label: q.prompt ?? q.label ?? t("ssh_answer") }, input);
    });
    card.append(
      h("div", { class: "zt-connect-head" }, appIcon("ic_info", "zt-icon is-large"),
        h("div", { class: "zt-connect-title" },
          h("strong", { text: t("ssh_questions_title") }),
          h("span", { class: "zt-env-row-meta", text: t("ssh_auth_questions_body") }))),
      h("div", { class: "zt-connect-form" }, inputs),
      h("div", { class: "zt-connect-actions" },
        textButton(t("cancel"), () => step({ cancel: true }), { tone: "muted" }),
        textButton(t("ssh_submit_answers"), () => {
          const answers = [...card.querySelectorAll(".field-input")].map((el) => el.value);
          step({ answers });
        }, { tone: "primary" })));
  }

  // Kick off the flow.
  step({});
  return page;
}

export const sshConnectRoute = {
  title: (params) => {
    // The host name arrives async; the page overrides the topbar once loaded.
    return t("connect");
  },
  parent: "/environments",
  render: sshConnectPage,
};
