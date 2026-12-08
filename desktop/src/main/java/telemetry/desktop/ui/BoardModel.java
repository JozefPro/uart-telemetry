package telemetry.desktop.ui;

import javafx.scene.Group;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.Box;

/** A generic sensor board drawn with JavaFX primitives. */
final class BoardModel {
    private final Group geometry = new Group();

    BoardModel() {
        geometry.getChildren().addAll(
                part(128, 78, 4, 0, 0, 0, Color.web("#207465")),
                part(29, 24, 5, 0, 0, -4, Color.web("#283039")),
                part(22, 16, 8, 48, 0, -4, Color.web("#b5bdc4")),
                part(14, 21, 4, -41, 12, -3, Color.web("#b58c40")));
        for (int i = 0; i < 10; i++) {
            double x = -46 + i * 10;
            geometry.getChildren().addAll(
                    part(5, 6, 2, x, -31, -2.5, Color.web("#d2ae58")),
                    part(5, 6, 2, x, 31, -2.5, Color.web("#d2ae58")));
        }
    }

    Group geometry() {
        return geometry;
    }

    private static Box part(double width, double height, double depth,
                            double x, double y, double z, Color color) {
        Box part = new Box(width, height, depth);
        part.setTranslateX(x);
        part.setTranslateY(y);
        part.setTranslateZ(z);
        part.setMaterial(new PhongMaterial(color));
        return part;
    }
}
