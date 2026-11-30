import { inject } from '@angular/core';
import { HttpContextToken, HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { catchError, switchMap, throwError } from 'rxjs';
import { environment } from '../../environments/environment';
import { AuthService } from './auth.service';

const REFRESH_RETRY = new HttpContextToken<boolean>(() => false);

export const authInterceptor: HttpInterceptorFn = (req, next) => {
  const auth = inject(AuthService);
  const token = auth.getToken();
  const isXfcsApi = req.url.startsWith(environment.apiUrl);
  const request = token && isXfcsApi
    ? req.clone({ setHeaders: { Authorization: `Bearer ${token}` } })
    : req;

  return next(request).pipe(
    catchError((error: HttpErrorResponse) => {
      const mayRefresh = error.status === 401 && isXfcsApi && !request.context.get(REFRESH_RETRY);
      if (!mayRefresh) return throwError(() => error);

      return auth.refreshAccessToken().pipe(
        switchMap(ok => {
          const renewed = auth.getToken();
          if (!ok || !renewed) {
            auth.redirectToExnrLogin();
            return throwError(() => error);
          }
          const retry = req.clone({
            context: req.context.set(REFRESH_RETRY, true),
            setHeaders: { Authorization: `Bearer ${renewed}` }
          });
          return next(retry);
        })
      );
    })
  );
};
