import { CommonModule } from '@angular/common';
import { Component, OnInit, inject } from '@angular/core';
import { Router } from '@angular/router';
import { AuthService } from './auth.service';

@Component({
  selector: 'app-sso-callback',
  standalone: true,
  imports: [CommonModule],
  template: `<div class="sso-callback-container"><p>Completing EXNR sign-in…</p></div>`,
  styles: [`.sso-callback-container{display:flex;justify-content:center;align-items:center;min-height:100vh;padding:24px}`]
})
export class SsoCallbackComponent implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);

  ngOnInit(): void {
    const url = new URL(window.location.href);
    const fragment = new URLSearchParams(url.hash.replace(/^#/, ''));
    const token = fragment.get('token');
    const returnUrl = this.safeReturnUrl(fragment.get('returnUrl'));
    const error = fragment.get('error');

    // Replace the current entry before any API call, render, copy, or navigation can
    // retain the JWT. URI fragments are not sent to NGINX in the first place.
    window.history.replaceState(window.history.state, '', url.pathname);

    if (!token || error) {
      this.auth.redirectToExnrLogin(returnUrl);
      return;
    }

    this.auth.handleSsoCallback(token).subscribe({
      next: () => {
        if (this.auth.isAuthenticated()) void this.router.navigateByUrl(returnUrl, { replaceUrl: true });
        else this.auth.redirectToExnrLogin(returnUrl);
      },
      error: () => this.auth.redirectToExnrLogin(returnUrl)
    });
  }

  private safeReturnUrl(value: string | null): string {
    if (!value || !value.startsWith('/') || value.startsWith('//') || value.includes('://')) return '/dashboard';
    return value;
  }
}
