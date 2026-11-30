export const environment = {
  production: false,
  apiUrl: '/xfcs-reloader/api',
  // Use the consolidated NGINX origin in development so the HttpOnly refresh cookie is same-origin.
  exnrAuthUrl: '/exensio-reload/api/auth',
  exnrSsoUrl: '/exensio-reload/api/auth/sso/initiate',
  featureFlags: {
    xfcsReloaderEnabled: true
  }
};
