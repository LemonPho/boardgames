import { Bell, User, Home } from "lucide-react";
import { useUIContext } from "../../context/UIContext";
import Dropdown from "../util/Dropdown";
import NotificationsPanel from "../notifications/NotificationsPanel";
import { useAuthenticationContext } from "../../context/AuthenticationContext";
import { useUserContext } from "../../context/UserContext";
import { useNotificationsContext } from "../../context/NotificationsContext";
import { Link } from "react-router-dom";

export default function Header() {
  const { user } = useUserContext();
  const { togglePanel, closePanel } = useUIContext();
  const { logoutUser } = useAuthenticationContext();
  const { unreadCount } = useNotificationsContext();

  const handleLogout = async (): Promise<void> => {
    // logoutUser clears the token, which drives UserContext to clear the user.
    // Don't re-fetch the current user here — doing so fires a needless (and
    // now-unauthenticated) /users/current call right after logging out.
    await logoutUser();
    closePanel();
  }

  return(
    // Top inset clears the notch/status bar in the installed app; it's 0 in a
    // normal browser tab, so the padding there stays py-3.
    <header className="bg-white border-b border-gray-200 px-6 pt-[calc(0.75rem+env(safe-area-inset-top))] pb-3 flex items-center justify-between">
      <Link to={"/"} className="font-semibold text-gray-800 text-lg"><Home></Home></Link>

      <div className="flex items-center gap-2">
      {/* Notification bell */}
        {user && 
          <div className="relative">
            <button
              onClick={(event) => {togglePanel('notifications'); event.stopPropagation();}}
              className="w-9 h-9 flex items-center justify-center border border-gray-200 rounded-lg hover:bg-gray-50 transition relative"
            >
              <Bell size={18} className="text-gray-600" />
              {unreadCount > 0 && (
                <span className="absolute -top-1 -right-1 min-w-4 h-4 px-1 flex items-center justify-center text-[10px] font-semibold text-white bg-red-500 rounded-full">
                  {unreadCount}
                </span>
              )}
            </button>
            <NotificationsPanel />

          </div>
        }
        {/* Profile */}
        <div className="relative">
          <button
            onClick={(event) => {togglePanel('profile'); event.stopPropagation();}}
            className="w-9 h-9 flex items-center justify-center border border-gray-200 rounded-lg hover:bg-gray-50 transition"
          >
            <User size={18} className="text-gray-600" />
          </button>

          {user &&
            <Dropdown id="profile">
              <Link
                to={`/profile/${user.username}`}
                onClick={closePanel}
                className="block w-full text-left px-4 py-2 text-sm text-gray-600 hover:bg-gray-50"
              >
                {user?.username}
              </Link>
              <hr className="border-gray-100" />
              <button
                onClick={handleLogout}
                className="block w-full text-left px-4 py-2 text-sm text-gray-600 hover:bg-gray-50"
              >
                Sign out
              </button>
            </Dropdown>
          }

          {user == null && 
            <Dropdown id="profile">
              <Link 
                to={"/login"}
                className="block w-full text-left px-4 py-2 text-sm text-gray-600 hover:bg-gray-50"
              >
                Login
              </Link>

              <hr className="border-gray-100" />

              <Link 
                to={"/register"}
                className="block w-full text-left px-4 py-2 text-sm text-gray-600 hover:bg-gray-50"
              >
                Register
              </Link>
            </Dropdown>
          }
        </div>
      </div>
    </header>
  )
}