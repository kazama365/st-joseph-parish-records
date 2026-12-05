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

const photoForm = document.querySelector('[data-id-photo-form]');
if (photoForm) {
  const camera = photoForm.elements.cameraPhoto;
  const saved = photoForm.elements.photo;
  const status = photoForm.querySelector('[data-id-photo-status]');
  const submit = photoForm.querySelector('button');
  const maxBytes = 2 * 1024 * 1024;
  let selection = 0;

  function reportPhoto(message) {
    status.textContent = message;
    status.hidden = !message;
  }

  saved.addEventListener('change', () => {
    selection++;
    submit.disabled = false;
    if (!saved.files.length) return;
    camera.value = '';
    if (saved.files[0].size > maxBytes) {
      saved.value = '';
      reportPhoto('Choose a JPEG or PNG photo up to 2 MB.');
    } else reportPhoto('Saved photo selected.');
  });

  camera.addEventListener('change', async () => {
    const selected = ++selection;
    const photo = camera.files[0];
    if (!photo) {
      submit.disabled = false;
      reportPhoto('');
      return;
    }
    saved.value = '';
    submit.disabled = true;
    reportPhoto('Preparing your photo…');
    try {
      const image = await createImageBitmap(photo);
      try {
        if (selection !== selected) return;
        const scale = Math.min(1, 1800 / Math.max(image.width, image.height));
        const canvas = document.createElement('canvas');
        canvas.width = Math.round(image.width * scale);
        canvas.height = Math.round(image.height * scale);
        const drawing = canvas.getContext('2d', {alpha: false});
        drawing.fillStyle = '#fff';
        drawing.fillRect(0, 0, canvas.width, canvas.height);
        drawing.drawImage(image, 0, 0, canvas.width, canvas.height);
        const jpeg = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', 0.8));
        if (selection !== selected) return;
        if (!jpeg || jpeg.size > maxBytes) throw Error('Photo encoding failed.');
        const files = new DataTransfer();
        files.items.add(new File([jpeg], 'photo-id.jpg', {type: 'image/jpeg'}));
        camera.files = files.files;
        reportPhoto('Photo ready. Submit it when you’re ready.');
      } finally {
        image.close();
      }
    } catch {
      if (selection !== selected) return;
      if (photo.size <= maxBytes && ['image/jpeg', 'image/png'].includes(photo.type)) {
        reportPhoto('Photo selected. Submit it when you’re ready.');
      } else {
        camera.value = '';
        reportPhoto('This photo could not be prepared. Choose a saved JPEG or PNG image up to 2 MB.');
      }
    } finally {
      if (selection === selected) submit.disabled = false;
    }
  });
}

const notificationBadges = Array.from(document.querySelectorAll('[data-notifications]'));
if (notificationBadges.length) {
  const endpoint = '/notification-count/' + notificationBadges[0].dataset.notifications;
  let checking = false;
  async function refreshNotifications() {
    if (document.hidden || checking) return;
    checking = true;
    try {
      const response = await fetch(endpoint, {cache: 'no-store'});
      if (response.status === 401 || response.status === 403) {
        clearInterval(notificationTimer);
        document.removeEventListener('visibilitychange', refreshNotifications);
        return;
      }
      if (!response.ok) return;
      const {unread} = await response.json();
      for (const badge of notificationBadges) {
        badge.textContent = unread;
        badge.hidden = unread === 0;
        badge.setAttribute('aria-label', unread + ' unread');
      }
    } catch {
      // The next refresh can recover from a transient connection failure.
    } finally {
      checking = false;
    }
  }
  const notificationTimer = setInterval(refreshNotifications, 30000);
  document.addEventListener('visibilitychange', refreshNotifications);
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
