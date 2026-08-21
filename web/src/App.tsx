import { QueryBuilder } from './components/builder/QueryBuilder';
import { ModelBrowser } from './components/ModelBrowser';
import { PanelTabs } from './components/panels/PanelTabs';
import { TopBar } from './components/TopBar';
import { AppProvider } from './state/AppContext';

export function App() {
  return (
    <AppProvider>
      <div className="app">
        <TopBar />
        <div className="app-body">
          <ModelBrowser />
          <QueryBuilder />
          <PanelTabs />
        </div>
      </div>
    </AppProvider>
  );
}
