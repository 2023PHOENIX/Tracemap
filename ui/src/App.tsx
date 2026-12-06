import React, { useEffect, useState } from 'react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { getSessionToken } from './api/client';
import { HomePage } from './pages/HomePage';
import { ExplorerPage } from './pages/ExplorerPage';
import { CoveragePage } from './pages/CoveragePage';
import { SettingsPage } from './pages/SettingsPage';

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      refetchOnWindowFocus: false,
      retry: 1,
    },
  },
});

type View =
  | { page: 'home' }
  | { page: 'explorer'; repoId: number }
  | { page: 'coverage'; repoId: number }
  | { page: 'settings'; repoId: number };

export const App: React.FC = () => {
  const [view, setView] = useState<View>({ page: 'home' });

  useEffect(() => {
    getSessionToken();
  }, []);

  return (
    <QueryClientProvider client={queryClient}>
      {view.page === 'home' && (
        <HomePage onOpenRepo={(repoId) => setView({ page: 'explorer', repoId })} />
      )}
      {view.page === 'explorer' && (
        <ExplorerPage
          repoId={view.repoId}
          onBackHome={() => setView({ page: 'home' })}
          onOpenCoverage={() => setView({ page: 'coverage', repoId: view.repoId })}
          onOpenSettings={() => setView({ page: 'settings', repoId: view.repoId })}
        />
      )}
      {view.page === 'coverage' && (
        <CoveragePage
          repoId={view.repoId}
          onBack={() => setView({ page: 'explorer', repoId: view.repoId })}
        />
      )}
      {view.page === 'settings' && (
        <SettingsPage
          repoId={view.repoId}
          onBack={() => setView({ page: 'explorer', repoId: view.repoId })}
        />
      )}
    </QueryClientProvider>
  );
};

export default App;
