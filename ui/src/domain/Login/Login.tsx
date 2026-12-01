import { Button, ConfigProvider, Typography } from "antd";
import { useState } from "react";
import { mgr } from "../../config/authConfig";
import { getPostLoginTarget } from "../../config/basePath";
import {
  ColorSchemeOption,
  ThemeMode,
  defaultColorScheme,
  defaultThemeMode,
  getThemeConfig,
} from "../../config/themeConfig";
import logo from "./logo.svg";
import logoDark from "./logo-dark.svg";
import { LoginAnnouncements } from "@/modules/announcements/components/LoginAnnouncements";
import "./Login.css";

const { Title, Text } = Typography;

const Login = () => {
  const savedScheme = (localStorage.getItem("terrakube-color-scheme") as ColorSchemeOption) || defaultColorScheme;
  const savedThemeMode = (localStorage.getItem("terrakube-theme-mode") as ThemeMode) || defaultThemeMode;

  return (
    <ConfigProvider theme={getThemeConfig(savedScheme, savedThemeMode)}>
      <LoginContent themeMode={savedThemeMode} />
    </ConfigProvider>
  );
};

const LoginContent = ({ themeMode }: { themeMode: ThemeMode }) => {
  const [signinError, setSigninError] = useState<string | null>(null);
  const [isSigningIn, setIsSigningIn] = useState(false);

  const handleSignIn = () => {
    setSigninError(null);
    setIsSigningIn(true);
    // The state carries the page the user opened (e.g. a deep link to a run) back through the identity
    // provider, so the sign-in callback can return there instead of the base path.
    // signinRedirect() can reject (e.g. identity provider unreachable) before it navigates away.
    mgr.signinRedirect({ state: getPostLoginTarget() }).catch(() => {
      setIsSigningIn(false);
      setSigninError("Unable to reach the identity provider. Please try again in a moment.");
    });
  };

  return (
    <div className="login-container">
      <LoginAnnouncements />
      <div className="login-card">
        <img src={themeMode === "dark" ? logoDark : logo} alt="Terrakube" className="login-logo" />
        <Title level={3}>Sign in to Terrakube</Title>
        <Text type="secondary">Click below to continue with your identity provider.</Text>
        <Button type="primary" block size="large" loading={isSigningIn} onClick={handleSignIn}>
          Sign in
        </Button>
        {signinError && <Text type="danger">{signinError}</Text>}
      </div>
    </div>
  );
};

export default Login;
