import { APP_INITIALIZER, ApplicationConfig, inject, provideZoneChangeDetection } from '@angular/core';
import { provideRouter } from '@angular/router';
import { provideAnimationsAsync } from '@angular/platform-browser/animations/async';
import { provideHttpClient, withFetch, withInterceptors } from '@angular/common/http';

import { routes } from './app.routes';
import { authInterceptor } from './auth/auth.interceptor';
import { AuthService } from './auth/auth.service';

function exnrSsoInitializer(): () => Promise<void> {
  const auth = inject(AuthService);
  return async () => {
    if (window.location.pathname.includes('/sso-callback')) return;

    // First try EXNR's refresh cookie. Only redirect to the SSO start endpoint when
    // there is no renewable EXNR session.
    await auth.initializeSession();
    if (!auth.isAuthenticated()) auth.redirectToExnrLogin();
  };
}

export const appConfig: ApplicationConfig = {
  providers: [
    provideZoneChangeDetection({ eventCoalescing: true }),
    provideRouter(routes),
    provideAnimationsAsync(),
    provideHttpClient(withFetch(), withInterceptors([authInterceptor])),
    { provide: APP_INITIALIZER, useFactory: exnrSsoInitializer, multi: true }
  ]
};
