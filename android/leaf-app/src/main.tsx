import { createRoot } from "react-dom/client";
import { createLeafAndroidBridge } from "./bridge/android-bridge";
import { LeafApp } from "./LeafApp";

function bootstrap(): void {
  const container = document.getElementById("root");
  if (!container) {
    throw new Error("Missing #root element");
  }

  const bridge = createLeafAndroidBridge();
  const root = createRoot(container);
  root.render(<LeafApp bridge={bridge} />);
}

bootstrap();
