for (const button of document.querySelectorAll('[data-password-eye]')) {
  const input = button.previousElementSibling;
  const label = button.getAttribute('aria-label').replace(/^Show /, '');
  button.addEventListener('click', () => {
    const visible = input.type === 'password';
    input.type = visible ? 'text' : 'password';
    button.setAttribute('aria-pressed', String(visible));
    button.setAttribute('aria-label', (visible ? 'Hide ' : 'Show ') + label);
    button.title = visible ? 'Hide password' : 'Show password';
  });
}

const passkeyButton = document.querySelector('[data-passkey-step]');
if (passkeyButton) {
  const feedback = document.querySelector('#passkey-status');
  async function post(step, payload) {
    const endpoint = passkeyButton.dataset.passkeyEndpoint || '/passkey';
    const response = await fetch(endpoint + '/' + step, {
      method: 'POST',
      credentials: 'same-origin',
      headers: {
        'Content-Type': 'application/json',
        'RequestVerificationToken': passkeyButton.dataset.csrf
      },
      body: JSON.stringify(payload)
    });
    const result = await response.json();
    if (!response.ok) throw Error(result.error || 'The passkey check could not be completed.');
    return result;
  }

  passkeyButton.addEventListener('click', async () => {
    const register = passkeyButton.dataset.passkeyStep === 'register';
    const credentialType = window.PublicKeyCredential;
    const parse = register ? credentialType?.parseCreationOptionsFromJSON : credentialType?.parseRequestOptionsFromJSON;
    if (!window.isSecureContext || !navigator.credentials || !parse) {
      feedback.textContent = 'Open this page in an up-to-date browser on a device with passkeys enabled.';
      return;
    }
    passkeyButton.disabled = true;
    feedback.textContent = 'Follow the verification prompt on your device.';
    try {
      const options = await post('options', {});
      const request = {publicKey: parse.call(credentialType, options.publicKey)};
      const credential = register ? await navigator.credentials.create(request) : await navigator.credentials.get(request);
      if (!credential) throw Error('No passkey was returned by the device.');
      await post('complete', credential.toJSON());
      window.location.assign(passkeyButton.dataset.passkeyReturn || '/');
    } catch (error) {
      feedback.textContent = error.name === 'NotAllowedError'
        ? 'The device check was cancelled or timed out. Try again.'
        : error.name === 'SecurityError' ? 'Open the parish website using its official address.' : error.message;
      passkeyButton.disabled = false;
    }
  });
}
