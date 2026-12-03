import { AppRegistry } from 'react-native';
import { registerGlobals } from '@livekit/react-native';
import App from './App';
import { name as appName } from './app.json';

// The WebRTC globals and polyfills that livekit-client needs, before it is used
registerGlobals();

AppRegistry.registerComponent(appName, () => App);
