#include "ReShade.fxh"

uniform float Contrast <
    ui_label = "Contrast";
    ui_type = "slider";
    ui_min = 0.5;
    ui_max = 1.5;
    ui_step = 0.01;
> = 1.06;

uniform float Saturation <
    ui_label = "Saturation";
    ui_type = "slider";
    ui_min = 0.0;
    ui_max = 2.0;
    ui_step = 0.01;
> = 1.08;

uniform float Exposure <
    ui_label = "Exposure";
    ui_type = "slider";
    ui_min = -1.0;
    ui_max = 1.0;
    ui_step = 0.01;
> = 0.0;

float4 ColorGrade(float4 position : SV_Position, float2 uv : TEXCOORD) : SV_Target
{
    float4 original = tex2D(ReShade::BackBuffer, uv);
    float3 color = original.rgb * exp2(Exposure);
    float luma = dot(color, float3(0.2126, 0.7152, 0.0722));
    color = lerp(luma.xxx, color, Saturation);
    color = (color - 0.5) * Contrast + 0.5;
    return float4(saturate(color), original.a);
}

technique LibertyColorGrade
{
    pass
    {
        VertexShader = PostProcessVS;
        PixelShader = ColorGrade;
    }
}
