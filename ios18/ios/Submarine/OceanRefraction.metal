#include <metal_stdlib>
using namespace metal;

[[ stitchable ]] float2 oceanRefraction(float2 position, device const float *lenses, int count) {
    for (int index = 0; index + 4 < count; index += 5) {
        float2 delta = position - float2(lenses[index], lenses[index + 1]);
        float2 halfSize = float2(lenses[index + 2], lenses[index + 3]);
        float radius = min(lenses[index + 4], min(halfSize.x, halfSize.y));
        float2 edge = abs(delta) - (halfSize - radius);
        float2 roundPart = max(edge, 0.0);
        float distance = length(roundPart) + min(max(edge.x, edge.y), 0.0) - radius;
        if (distance >= 0.0 || distance < -20.0) {
            continue;
        }

        // Bend the image through the beveled rim. Keep the centre optically flat.
        float2 normal = length(roundPart) > 0.001 ? normalize(roundPart)
            : (edge.x > edge.y ? float2(1.0, 0.0) : float2(0.0, 1.0));
        normal *= sign(delta);
        float depth = -distance;
        float bend = 7.0 * smoothstep(0.0, 3.0, depth) * (1.0 - smoothstep(3.0, 20.0, depth));
        return position - bend * normal;
    }
    return position;
}
