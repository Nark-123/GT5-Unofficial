package gregtech.api.pollution.effect;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.DoubleFunction;
import java.util.function.DoubleUnaryOperator;

@FunctionalInterface
public interface Response {

    double at(double x);

    static Response constant(double y) {
        return x -> y;
    }

    static Builder builder() {
        return new Builder();
    }

    static Response points(double... valueResultPairs) {
        if (valueResultPairs.length < 4 || valueResultPairs.length % 2 != 0) {
            throw new IllegalArgumentException("Expected at least two value/result pairs");
        }
        double[] values = new double[valueResultPairs.length / 2];
        double[] results = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            values[i] = valueResultPairs[2 * i];
            results[i] = valueResultPairs[2 * i + 1];
            if (!Double.isFinite(values[i]) || !Double.isFinite(results[i])) {
                throw new IllegalArgumentException("Values and results must be finite");
            }
            if (i > 0 && values[i] <= values[i - 1]) {
                throw new IllegalArgumentException("Values must be strictly increasing");
            }
        }
        return value -> {
            if (value <= values[0]) return results[0];
            for (int i = 1; i < values.length; i++) {
                if (value <= values[i]) {
                    double t = (value - values[i - 1]) / (values[i] - values[i - 1]);
                    return results[i - 1] + t * (results[i] - results[i - 1]);
                }
            }
            return results[results.length - 1];
        };
    }

    final class Builder {

        private static final double DEFAULT_SMOOTHING_PERCENT = 5;
        private static final double DERIVATIVE_STEP = 1e-4;

        private final List<Point> points = new ArrayList<>();

        private Builder() {}

        public Builder startingPoint(double x, double y) {
            if (!points.isEmpty()) throw new IllegalStateException("Starting point already set");
            validatePoint(x, y);
            points.add(new Point(x, y, plateau(y), 0));
            return this;
        }

        public Builder linearTo(double x, double y) {
            validateSegment(x, y);
            return addSegment(x, y, t -> t, t -> new Derivatives(1, 0));
        }

        public Builder quadraticTo(double x, double y) {
            validateSegment(x, y);
            return addSegment(x, y, t -> t * t, t -> new Derivatives(2 * t, 2));
        }

        public Builder customTo(double x, double y, DoubleUnaryOperator shape) {
            return customTo(x, y, shape, null);
        }

        public Builder customTo(double x, double y, DoubleUnaryOperator shape, DoubleUnaryOperator firstDerivative,
            DoubleUnaryOperator secondDerivative) {
            Objects.requireNonNull(firstDerivative);
            Objects.requireNonNull(secondDerivative);
            return customTo(x, y, shape,
                t -> new Derivatives(firstDerivative.applyAsDouble(t), secondDerivative.applyAsDouble(t)));
        }

        private Builder customTo(double x, double y, DoubleUnaryOperator shape, DoubleFunction<Derivatives> derivatives) {
            Objects.requireNonNull(shape);
            validateSegment(x, y);

            double start = shape.applyAsDouble(0);
            double range = shape.applyAsDouble(1) - start;
            DoubleUnaryOperator normalized = normalizeEndpoints(shape, start, range);
            if (derivatives == null) return addSegment(x, y, normalized, t -> numericalDerivatives(normalized, t));

            return addSegment(x, y, normalized, t -> {
                Derivatives d = derivatives.apply(t);
                return new Derivatives(d.firstDerivative / range, d.secondDerivative / range);
            });
        }

        public Builder smoothPoint() {
            return smoothPoint(DEFAULT_SMOOTHING_PERCENT);
        }

        public Builder smoothPoint(double percent) {
            if (points.isEmpty()) throw new IllegalStateException("Set the starting point first");
            if (!(percent >= 0 && percent <= 100))
                throw new IllegalArgumentException("Smoothing must be in [0, 100]");

            int index = points.size() - 1;
            Point point = points.get(index);
            points.set(index, new Point(point.x, point.y, point.incoming, percent));
            return this;
        }

        public Response build() {
            int size = points.size();
            if (size == 0) throw new IllegalStateException("Set the starting point first");
            double endY = points.get(size - 1).y;
            if (size == 1) return constant(endY);

            Segment plateau = plateau(endY);
            double[] left = new double[size];
            double[] right = new double[size];
            resolveWindowOverlaps(left, right);

            double[] ends = new double[2 * size];
            Response[] curve = new Response[ends.length];
            int count = 0;

            for (int i = 0; i < size; i++) {
                Point point = points.get(i);
                ends[count] = left[i];
                curve[count++] = point.incoming.response;

                if (point.smoothingPercent > 0) {
                    ends[count] = right[i];
                    curve[count++] = quinticTransition(point.x, left[i], right[i],
                        point.incoming, i + 1 < size ? points.get(i + 1).incoming : plateau);
                }
            }

            int length = count;
            return x -> {
                for (int i = 0; i < length; i++) {
                    if (x <= ends[i]) return curve[i].at(x);
                }
                return endY;
            };
        }

        private void resolveWindowOverlaps(double[] left, double[] right) {
            int size = points.size();
            for (int i = 0; i < size; i++) {
                Point point = points.get(i);
                double c = point.x;
                double a = i > 0 ? points.get(i - 1).x : Double.NEGATIVE_INFINITY;
                double b = i + 1 < size ? points.get(i + 1).x : Double.POSITIVE_INFINITY;
                double w = 0;
                if (point.smoothingPercent > 0) {
                    double fraction = point.smoothingPercent / 100;
                    w = Math.min(i > 0 ? scaledLength(a, c, fraction) : Double.POSITIVE_INFINITY,
                        i + 1 < size ? scaledLength(c, b, fraction) : Double.POSITIVE_INFINITY);
                    if (w == 0) throw new IllegalStateException("Unrepresentable smoothing width at " + c);
                }

                left[i] = Math.max(a, c - w);
                right[i] = Math.min(b, c + w);
                if (i == 0 || right[i - 1] <= left[i]) continue;

                double split = Math.max(left[i], Math.min(a * 0.5 + c * 0.5, right[i - 1]));
                left[i - 1] = Math.max(left[i - 1], a - (split - a));
                right[i - 1] = left[i] = split;
                right[i] = Math.min(right[i], c + (c - split));
            }
        }

        private static double scaledLength(double left, double right, double fraction) {
            double length = right - left;
            return Double.isFinite(length) ? fraction * length : fraction * right - fraction * left;
        }

        private static Response quinticTransition(double center, double left, double right, Segment before,
            Segment after) {
            double h = right - left;
            if (!(left < center && center < right) || !Double.isFinite(h))
                throw new IllegalStateException("Unrepresentable smoothing window at " + center);

            Derivatives start = before.derivatives.apply(left);
            Derivatives end = after.derivatives.apply(right);
            double a0 = before.response.at(left);
            double a1 = h * start.firstDerivative;
            double a2 = 0.5 * (h * start.secondDerivative) * h;
            double v = after.response.at(right) - (a0 + a1 + a2);
            double d = h * end.firstDerivative - (a1 + 2 * a2);
            double q = (h * end.secondDerivative) * h - 2 * a2;
            double a3 = 10 * v - 4 * d + 0.5 * q;
            double a4 = -15 * v + 7 * d - q;
            double a5 = 6 * v - 3 * d + 0.5 * q;

            return x -> {
                double t = (x - left) / h;
                return ((((a5 * t + a4) * t + a3) * t + a2) * t + a1) * t + a0;
            };
        }

        private void validateSegment(double x, double y) {
            if (points.isEmpty()) throw new IllegalStateException("Set the starting point first");
            validatePoint(x, y);
        }

        private void validatePoint(double x, double y) {
            if (!Double.isFinite(x) || !points.isEmpty() && x <= points.get(points.size() - 1).x)
                throw new IllegalArgumentException("X coordinates must be finite and strictly increasing");
            if (!Double.isFinite(y)) throw new IllegalArgumentException("Y coordinates must be finite");
        }

        private Builder addSegment(double x, double y, DoubleUnaryOperator shape,
            DoubleFunction<Derivatives> derivatives) {
            Point start = points.get(points.size() - 1);
            double startX = start.x;
            double startY = start.y;
            double dx = x - startX;
            double dy = y - startY;
            double scale = dy / dx;
            Segment segment = new Segment(
                sample -> sample == x ? y : startY + shape.applyAsDouble((sample - startX) / dx) * dy,
                sample -> {
                    Derivatives d = derivatives.apply((sample - startX) / dx);
                    double secondDerivative = d.secondDerivative == 0 ? 0 : d.secondDerivative * scale / dx;
                    return new Derivatives(d.firstDerivative * scale, secondDerivative);
                });
            points.add(new Point(x, y, segment, 0));
            return this;
        }

        private static Segment plateau(double y) {
            return new Segment(constant(y), x -> new Derivatives(0, 0));
        }

        private static Derivatives numericalDerivatives(DoubleUnaryOperator shape, double t) {
            double step = DERIVATIVE_STEP;
            double y = shape.applyAsDouble(t);
            if (t >= step && t <= 1 - step) {
                double left = shape.applyAsDouble(t - step) - y;
                double right = shape.applyAsDouble(t + step) - y;
                return new Derivatives((right - left) / (2 * step), (right + left) / (step * step));
            }

            if (t > 0.5) step = -step;
            double first = shape.applyAsDouble(t + step) - y;
            double second = shape.applyAsDouble(t + 2 * step) - y;
            double third = shape.applyAsDouble(t + 3 * step) - y;
            return new Derivatives((4 * first - second) / (2 * step),
                (-5 * first + 4 * second - third) / (step * step));
        }

        private static DoubleUnaryOperator normalizeEndpoints(DoubleUnaryOperator shape, double start, double range) {
            if (start == 0 && range == 1) return shape;
            if (!Double.isFinite(range) || range == 0)
                throw new IllegalArgumentException("Invalid shape range");

            return t -> (shape.applyAsDouble(t) - start) / range;
        }

        private record Point(double x, double y, Segment incoming, double smoothingPercent) {}
        private record Derivatives(double firstDerivative, double secondDerivative) {}
        private record Segment(Response response, DoubleFunction<Derivatives> derivatives) {}
    }
}
