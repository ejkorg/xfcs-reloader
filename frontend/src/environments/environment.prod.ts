export const environment = {
  production: true,
  apiUrl: '/xfcs-reloader/api',
  // Exact EXNR endpoints exposed on the same HTTPS origin by NGINX.
  exnrAuthUrl: '/exensio-reload/api/auth',
  exnrSsoUrl: '/exensio-reload/api/auth/sso/initiate',
  featureFlags: {
    xfcsReloaderEnabled: true
  }
};
