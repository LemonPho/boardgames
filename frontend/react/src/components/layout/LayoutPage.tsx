import { Outlet } from 'react-router-dom'
import { useUIContext } from '../../context/UIContext';
import Header from './Header';
import { useAuthenticationContext } from '../../context/AuthenticationContext';
import { useEffect } from 'react';
import { useAlertsContext } from '../../context/AlertsContext';

export default function LayoutPage() {
  const { errorMessage, successMessage, infoMessage, setErrorMessage, setSuccessMessage, setInfoMessage, clearAlerts } = useAlertsContext();
  const { closePanel } = useUIContext();
  const { csrfInit } = useAuthenticationContext();

  const handleGeneralClick = (event: React.MouseEvent<HTMLDivElement>): void => {
    event.stopPropagation();
    closePanel();
    clearAlerts();
  }

  useEffect(() => {
    const fetchData = async (): Promise<void> => {
      await csrfInit();
    }

    fetchData();
  }, []);
  

  return (
    // Side insets: viewport-fit=cover lets the page run under a landscape notch, so
    // pad it back in (env() is 0 on devices and browsers without one).
    <div className="min-h-screen flex flex-col bg-gray-50 pl-[env(safe-area-inset-left)] pr-[env(safe-area-inset-right)]" onClick={handleGeneralClick}>

      <Header/>

      {/* Alerts. Above modals (z-50), so errors raised from inside a modal aren't
          hidden behind its overlay. Width capped to the viewport on small phones.
          Offset by the safe-area insets so they clear the notch in the installed app. */}
      <div className="fixed top-[calc(1rem+env(safe-area-inset-top))] right-[calc(1rem+env(safe-area-inset-right))] z-[60] flex flex-col gap-2 w-80 max-w-[calc(100vw-2rem)]">
        {errorMessage && (
          <div onClick={(event) => {setErrorMessage(""); event.stopPropagation()}} className="flex items-start gap-3 bg-white border border-red-200 text-red-700 rounded-xl shadow-lg px-4 py-3">
            <span className="text-red-400 mt-0.5">✕</span>
            <p className="text-sm">{errorMessage}</p>
          </div>
        )}
        {successMessage && (
          <div onClick={(event) => {setSuccessMessage(""); event.stopPropagation()}} className="flex items-start gap-3 bg-white border border-green-200 text-green-700 rounded-xl shadow-lg px-4 py-3">
            <span className="text-green-400 mt-0.5">✓</span>
            <p className="text-sm">{successMessage}</p>
          </div>
        )}
        {infoMessage && (
          <div onClick={(event) => {setInfoMessage(""); event.stopPropagation()}} className="flex items-start gap-3 bg-white border border-blue-200 text-blue-700 rounded-xl shadow-lg px-4 py-3">
            <span className="text-blue-400 mt-0.5">ℹ</span>
            <p className="text-sm">{infoMessage}</p>
          </div>
        )}
      </div>

      {/* Main content. One centered, width-limited column holds every page, with
          a consistent top gap — so pages just render their content without their
          own full-height/centering/width wrappers. */}
      <main className="flex-1 w-full max-w-4xl mx-auto px-4 sm:px-6 pt-10 pb-8 flex flex-col items-center">
        <Outlet />
      </main>

      {/* Footer */}
      {/* Bottom inset keeps the text above the home bar (0 without one). */}
      <footer className="border-t border-gray-200 bg-white px-6 pt-4 pb-[calc(1rem+env(safe-area-inset-bottom))] text-center text-sm text-gray-400">
        Boardgames © {new Date().getFullYear()}
      </footer>

    </div>
  )
}