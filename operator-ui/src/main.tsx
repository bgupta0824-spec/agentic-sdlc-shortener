import React from 'react';
import ReactDOM from 'react-dom/client';
import App from './App';
import { handleDemoRedirect } from './redirect';
import './styles.css';

if (!handleDemoRedirect()) {
  ReactDOM.createRoot(document.getElementById('root') as HTMLElement).render(
    <React.StrictMode>
      <App />
    </React.StrictMode>,
  );
}
