package dev.zerotermux.remote.data

/**
 * The page an unpaired browser lands on, served at `GET /`. Self-contained on purpose: the
 * remote server ships no assets, so the pairing form, its fetch calls and the already-paired
 * state are one HTML document. The credential arrives in the response body and as a
 * `Set-Cookie`; this page only relays it into the follow-up API calls, which send the cookie
 * automatically.
 */
internal const val PAIRING_PAGE_HTML = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Pair ZeroTermux Next</title>
<style>
  body { font-family: system-ui, sans-serif; margin: 0; min-height: 100vh;
         display: flex; align-items: center; justify-content: center; background: #101418; color: #e8eaed; }
  main { max-width: 24rem; padding: 2rem; text-align: center; }
  h1 { font-size: 1.25rem; font-weight: 600; }
  p { color: #9aa0a6; font-size: .9rem; line-height: 1.5; }
  input { font: inherit; font-size: 1.5rem; letter-spacing: .4em; text-align: center;
          width: 9rem; padding: .5rem; border-radius: .5rem; border: 1px solid #3c4043;
          background: #1c1f24; color: inherit; }
  button { font: inherit; margin-left: .75rem; padding: .55rem 1.1rem; border: 0;
           border-radius: .5rem; background: #8ab4f8; color: #062e6f; font-weight: 600; cursor: pointer; }
  #status { min-height: 1.4em; margin-top: 1rem; font-size: .9rem; color: #f28b82; }
  a { color: #8ab4f8; }
  [hidden] { display: none; }
</style>
</head>
<body>
<main>
  <section id="paired" hidden>
    <h1>Already paired</h1>
    <p>This browser is paired with the phone. Open the environment list to continue.</p>
    <p><a href="/api/environments">Open environments</a></p>
  </section>
  <section id="form">
    <h1>Pair this browser</h1>
    <p>On the phone, open Settings &rarr; Remote access &rarr; Pair a browser and enter the six-digit code it shows.</p>
    <form id="pair">
      <input id="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6"
             pattern="[0-9]{6}" placeholder="000000" aria-label="Pairing code" required>
      <button type="submit">Pair</button>
    </form>
    <p id="status" role="alert"></p>
  </section>
</main>
<script>
(function () {
  var status = document.getElementById('status');
  function showPaired() {
    document.getElementById('form').hidden = true;
    document.getElementById('paired').hidden = false;
  }
  function fail(text) { status.textContent = text; }
  fetch('/api/environments').then(function (res) {
    if (res.ok) showPaired();
  }).catch(function () {});
  document.getElementById('pair').addEventListener('submit', function (event) {
    event.preventDefault();
    var code = document.getElementById('code').value.trim();
    status.textContent = '';
    fetch('/api/pairing', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ code: code })
    }).then(function (res) { return res.json().then(function (body) { return { ok: res.ok, body: body }; }); })
      .then(function (result) {
        if (result.ok) { showPaired(); return; }
        var kind = result.body && result.body.error && result.body.error.kind;
        if (kind === 'pairing.wrong_code') {
          var left = result.body.error.attemptsLeft;
          fail(left > 0 ? 'Wrong code. ' + left + ' attempts left.' : 'Wrong code. The code is locked; ask the phone for a new one.');
        } else if (kind === 'pairing.expired') {
          fail('The code expired. Ask the phone for a new one.');
        } else if (kind === 'pairing.unavailable') {
          fail('No active code. Ask the phone to start pairing.');
        } else if (kind === 'pairing.already_paired') {
          showPaired();
        } else {
          fail('Pairing failed.');
        }
      }).catch(function () { fail('Pairing failed.'); });
  });
})();
</script>
</body>
</html>
"""
