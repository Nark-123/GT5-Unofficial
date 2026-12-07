package gregtech.api.pollution.effect;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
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

        private static final double DEFAULT_SMOOTHING_PERCENT = 10;
        private static final double DERIVATIVE_STEP = 1e-4;
        private static final double DAMPED_TOLERANCE = 1e-12;

        private final List<Point> points = new ArrayList<>();
        private BiFunction<Point, Segment, Segment> headExtension;
        private BiFunction<Point, Segment, Segment> tailExtension;

        private Builder() {}

        public Builder startingPoint(double x, double y) {
            if (!points.isEmpty()) throw new IllegalStateException("Starting point already set");
            points.add(new Point(x, y, plateau(y), 0));
            return this;
        }

        public Builder linearTo(double x, double y) {
            validateSegment(x);
            return addSegment(x, y, t -> t, t -> new Derivatives(1, 0));
        }

        public Builder quadraticTo(double x, double y) {
            validateSegment(x);
            return addSegment(x, y, t -> t * t, t -> new Derivatives(2 * t, 2));
        }

        public Builder customTo(double x, double y, DoubleUnaryOperator shape) {
            return customTo(x, y, shape, null);
        }

        // I'm sure no one will use this, but maybe someone will want
        // to model a response curve as accurately as possible
        public Builder customTo(double x, double y, DoubleUnaryOperator shape, DoubleUnaryOperator firstDerivative,
            DoubleUnaryOperator secondDerivative) {
            return customTo(x, y, shape, analyticDerivatives(firstDerivative, secondDerivative));
        }

        private Builder customTo(double x, double y, DoubleUnaryOperator shape, DoubleFunction<Derivatives> derivatives) {
            Objects.requireNonNull(shape);
            validateSegment(x);

            double start = shape.applyAsDouble(0);
            double range = shape.applyAsDouble(1) - start;
            DoubleUnaryOperator normalized = normalizeEndpoints(shape, start, range);
            if (derivatives == null) return addSegment(x, y, normalized, t -> numericalDerivatives(normalized, t));

            return addSegment(x, y, normalized, t -> {
                Derivatives d = derivatives.apply(t);
                return new Derivatives(d.firstDerivative / range, d.secondDerivative / range);
            });
        }

        public Builder setHeadFunction(DoubleUnaryOperator function) {
            headExtension = shiftedExtension(function, x -> numericalDerivatives(function, x));
            return this;
        }

        public Builder setHeadFunction(DoubleUnaryOperator function, DoubleUnaryOperator firstDerivative,
            DoubleUnaryOperator secondDerivative) {
            headExtension = shiftedExtension(function, analyticDerivatives(firstDerivative, secondDerivative));
            return this;
        }

        public Builder setTailFunction(DoubleUnaryOperator function) {
            tailExtension = shiftedExtension(function, x -> numericalDerivatives(function, x));
            return this;
        }

        public Builder setTailFunction(DoubleUnaryOperator function, DoubleUnaryOperator firstDerivative,
            DoubleUnaryOperator secondDerivative) {
            tailExtension = shiftedExtension(function, analyticDerivatives(firstDerivative, secondDerivative));
            return this;
        }

        public Builder setDampedHead(double x, double y) {
            headExtension = (point, adjacent) -> dampedExtension(point, adjacent, x, y, -1);
            return this;
        }

        public Builder setDampedTail(double x, double y) {
            tailExtension = (point, adjacent) -> dampedExtension(point, adjacent, x, y, 1);
            return this;
        }

        public Builder smoothPoint() {
            return smoothPoint(DEFAULT_SMOOTHING_PERCENT);
        }

        public Builder smoothPoint(double percent) {
            if (!(percent >= 0 && percent <= 50))
                throw new IllegalArgumentException("Smoothing must be in [0, 50]");
            if (points.isEmpty()) throw new IllegalStateException("Set the starting point first");

            int index = points.size() - 1;
            Point point = points.get(index);
            points.set(index, new Point(point.x, point.y, point.incoming, percent));
            return this;
        }

        public Response build() {
            int size = points.size();
            if (size == 0) throw new IllegalStateException("Set the starting point first");
            Point first = points.getFirst();
            Point last = points.getLast();
            double startX = first.x;
            double startY = first.y;
            double endY = last.y;
            Segment beforeStart = headExtension == null
                ? first.incoming
                : headExtension.apply(first, size > 1 ? points.get(1).incoming : null);
            Segment afterEnd = tailExtension == null
                ? plateau(endY)
                : tailExtension.apply(last, size > 1 ? last.incoming : null);
            if (size == 1) {
                return x -> {
                    if (x < startX) return beforeStart.response.at(x);
                    if (x > startX) return afterEnd.response.at(x);
                    return startY;
                };
            }

            double[] ends = new double[2 * size];
            Response[] curve = new Response[ends.length];
            int count = 0;

            for (int i = 0; i < size; i++) {
                Point point = points.get(i);
                Segment incoming = i == 0 ? beforeStart : point.incoming;
                double x = point.x;
                boolean smooth = point.smoothingPercent > 0;
                double halfWidth = 0;
                if (smooth) {
                    double previousX = i > 0 ? points.get(i - 1).x : Double.NEGATIVE_INFINITY;
                    double nextX = i + 1 < size ? points.get(i + 1).x : Double.POSITIVE_INFINITY;
                    halfWidth = Math.min(x - previousX, nextX - x) * (point.smoothingPercent / 100);
                }

                double left = x - halfWidth;
                ends[count] = left;
                curve[count++] = incoming.response;

                if (smooth) {
                    double right = x + halfWidth;
                    ends[count] = right;
                    curve[count++] = smoothTransition(
                        point, left, right, incoming, i + 1 < size ? points.get(i + 1).incoming : afterEnd);
                }
            }

            int length = count;
            return x -> {
                for (int i = 0; i < length; i++) {
                    if (x <= ends[i]) return curve[i].at(x);
                }
                return afterEnd.response.at(x);
            };
        }

        private static Response smoothTransition(Point point, double left, double right, Segment before,
            Segment after) {
            double center = point.x;
            if (!(left < center && center < right))
                throw new IllegalStateException("Unrepresentable smoothing window at " + center);

            double leftY = before.response.at(left);
            double centerY = point.y;
            double rightY = after.response.at(right);
            double leftSlope = (centerY - leftY) / (center - left);
            double rightSlope = (rightY - centerY) / (right - center);
            Derivatives middle = new Derivatives(harmonicMean(leftSlope, rightSlope), 0);

            Response leftHalf = quinticTransition(left, center, leftY, centerY, before.derivatives.apply(left), middle);
            Response rightHalf = quinticTransition(center, right, centerY, rightY, middle, after.derivatives.apply(right));
            return x -> {
                if (x < center) return leftHalf.at(x);
                if (x == center) return centerY;
                return rightHalf.at(x);
            };
        }

        private static double harmonicMean(double leftSlope, double rightSlope) {
            if (leftSlope == 0 || rightSlope == 0 || Math.signum(leftSlope) != Math.signum(rightSlope)) return 0;
            return 2 / (1 / leftSlope + 1 / rightSlope);
        }

        private static Response quinticTransition(double left, double right, double leftY, double rightY,
            Derivatives start, Derivatives end) {
            double h = right - left;
            double a0 = leftY;
            double a1 = h * start.firstDerivative;
            double a2 = 0.5 * (h * start.secondDerivative) * h;
            double v = rightY - (a0 + a1 + a2);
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

        private void validateSegment(double x) {
            if (points.isEmpty()) throw new IllegalStateException("Set the starting point first");
            if (!(x > points.getLast().x)) throw new IllegalArgumentException("X coordinates must be strictly increasing");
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
                    return new Derivatives(d.firstDerivative * scale, d.secondDerivative * scale / dx);
                });
            points.add(new Point(x, y, segment, 0));
            return this;
        }

        private static Segment plateau(double y) {
            return new Segment(constant(y), x -> new Derivatives(0, 0));
        }

        private static BiFunction<Point, Segment, Segment> shiftedExtension(DoubleUnaryOperator function,
            DoubleFunction<Derivatives> derivatives) {
            Objects.requireNonNull(function);
            return (point, adjacent) -> {
                double atJoin = function.applyAsDouble(point.x);
                return new Segment(
                    x -> x == point.x ? point.y : function.applyAsDouble(x) - atJoin + point.y,
                    derivatives);
            };
        }

        private static Segment dampedExtension(Point point, Segment adjacent, double guideX, double guideY,
            double direction) {
            double distance = direction * (guideX - point.x);
            if (!(distance > 0))
                throw new IllegalArgumentException("Guide X must be outside the curve on the extension side");

            double slope = adjacent == null ? 0 : adjacent.derivatives.apply(point.x).firstDerivative;
            if (slope == 0) return plateau(point.y);

            double outwardSlope = direction * slope;
            if (outwardSlope > 0) return logarithmicExtension(point, slope, direction, distance, guideY);
            if (!(point.y > 0))
                throw new IllegalArgumentException(
                    "An extension with a negative outward slope needs a positive Y to decay to zero");
            return exponentialExtension(point, -outwardSlope, direction, distance, guideY);
        }

        private static Segment logarithmicExtension(Point point, double slope, double direction, double distance,
            double guideY) {
            double speed = Math.abs(slope);
            double ratio = Math.clamp((guideY - point.y) / distance / speed, DAMPED_TOLERANCE, 1 - DAMPED_TOLERANCE);
            double low = 0;
            double high = 1;
            while (Math.log1p(high) / high > ratio) high *= 2;
            for (int i = 0; i < 64; i++) {
                double mid = (low + high) * 0.5;
                if (Math.log1p(mid) / mid > ratio) low = mid;
                else high = mid;
            }

            double bend = (low + high) * 0.5 / distance;
            double x0 = point.x;
            double y0 = point.y;
            return new Segment(
                x -> y0 + speed * (Math.log1p(bend * (direction * (x - x0))) / bend),
                x -> {
                    double denominator = 1 + bend * (direction * (x - x0));
                    return new Derivatives(slope / denominator, -(speed / denominator) * (bend / denominator));
                });
        }

        private static Segment exponentialExtension(Point point, double speed, double direction, double distance,
            double guideY) {
            double x0 = point.x;
            double y0 = point.y;
            double ratio = Math.clamp(guideY / y0, DAMPED_TOLERANCE, 1 - DAMPED_TOLERANCE);
            double initialRate = speed / y0;
            double targetRate = -Math.log(ratio) / distance;
            double finalRate;
            double bend;
            if (targetRate >= initialRate) {
                finalRate = targetRate + (targetRate - initialRate);
                bend = 1 / distance;
            } else {
                finalRate = targetRate * 0.5;
                bend = (initialRate - targetRate) / finalRate / distance;
            }

            // The exponent is d times a weighted average of the initial and final rates.
            Response response = x -> {
                double d = direction * (x - x0);
                double w = 1 / (1 + bend * d);
                return y0 * Math.exp(-d * (initialRate * w + finalRate * (1 - w)));
            };
            return new Segment(response, x -> {
                double d = direction * (x - x0);
                double w = 1 / (1 + bend * d);
                double wSquared = w * w;
                double rate = initialRate * wSquared + finalRate * (1 - wSquared);
                double rateDerivative = 2 * (finalRate - initialRate) * bend * wSquared * w;
                double y = response.at(x);
                return new Derivatives(-direction * y * rate, y * (rate * rate - rateDerivative));
            });
        }

        private static DoubleFunction<Derivatives> analyticDerivatives(DoubleUnaryOperator firstDerivative,
            DoubleUnaryOperator secondDerivative) {
            Objects.requireNonNull(firstDerivative);
            Objects.requireNonNull(secondDerivative);
            return x -> new Derivatives(firstDerivative.applyAsDouble(x), secondDerivative.applyAsDouble(x));
        }

        private static Derivatives numericalDerivatives(DoubleUnaryOperator function, double x) {
            double step = DERIVATIVE_STEP;
            double y = function.applyAsDouble(x);
            double left = function.applyAsDouble(x - step) - y;
            double right = function.applyAsDouble(x + step) - y;
            return new Derivatives((right - left) / (2 * step), (right + left) / (step * step));
        }

        private static DoubleUnaryOperator normalizeEndpoints(DoubleUnaryOperator shape, double start, double range) {
            if (start == 0 && range == 1) return shape;
            if (range == 0)
                throw new IllegalArgumentException("Invalid shape range");

            return t -> (shape.applyAsDouble(t) - start) / range;
        }

        private record Point(double x, double y, Segment incoming, double smoothingPercent) {}
        private record Derivatives(double firstDerivative, double secondDerivative) {}
        private record Segment(Response response, DoubleFunction<Derivatives> derivatives) {}
    }
}
