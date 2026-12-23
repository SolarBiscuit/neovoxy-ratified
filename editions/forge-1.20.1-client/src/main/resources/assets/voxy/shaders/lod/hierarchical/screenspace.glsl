
//All the screenspace computuation code, hiz culling + size/screenspace AABB size computation
// to determin whether child node should be visited
// it controls the actions of the traversal logic
//NOTEEE!!! SO can do a few things, technically since atm its split not useing persistent threads
// can use mesh shaders to do rasterized occlution directly with a meshdrawindirect, one per layer
//Persistent threads might still be viable/usable since the inital lods supplied to the culler are mixed level
// (basiclly the minimum guarenteed value, like dont supply a top level lod right in front of the camera, since that is guarenteed not to, never be that level)
// do this based on camera distance computation

//changing the base level/root of the graph for some nodes can be really tricky and incorrect so might not be worth it but it should help
// substantually for performance (for both persistent threads and incremental)


#import <voxy:util/depthutils.glsl>

layout(binding = HIZ_BINDING) uniform sampler2D hizDepthSampler;

//TODO: maybe do spher bounds aswell? cause they have different accuracies but are both over estimates (liberals (non conservative xD))
// so can do &&

bool within(vec2 a, vec2 b, vec2 c) {
    return all(lessThan(a,b)) && all(lessThan(b, c));
}

bool within(vec3 a, vec3 b, vec3 c) {
    return all(lessThan(a,b)) && all(lessThan(b, c));
}

bool within(float a, float b, float c) {
    return a<b && b<c;
}

float crossMag(vec2 a, vec2 b) {
    return abs(a.x*b.y-b.x*a.y);
}

bool checkPointInView(vec4 point) {
    return within(vec3(-point.w,-point.w,0.0f), point.xyz, vec3(point.w));
}

vec3 _minBB = vec3(0.0f);
vec3 _maxBB = vec3(0.0f);
bool _frustumCulled = false;

float _screenSize = 0.0f;
float _hizHiddenFraction = 0.0f;

#ifdef TAA
vec2 getTAA();
#endif

UnpackedNode node22;
//Sets up screenspace with the given node id, returns true on success false on failure/should not continue
//Accesses data that is setup in the main traversal and is just shared to here
void setupScreenspace(in UnpackedNode node) {
    //TODO: Need to do aabb size for the nodes, it must be an overesimate of all the children

    node22 = node;
    /*
    Transform transform = transforms[getTransformIndex(node)];

    vec3 point = VP*(((transform.transform*vec4((node.pos<<node.lodLevel) - transform.originPos.xyz, 1))
                    + (transform.worldPos.xyz-camChunkPos))-camSubChunk);
                    */


    vec3 basePos = vec3(((node.pos<<node.lodLevel)-camSecPos)<<5)-camSubSecPos;

    _frustumCulled = outsideFrustum(frustum, basePos, float(32<<node.lodLevel));

    //Fast exit
    if (_frustumCulled) {
        return;
    }

    //TODO: CHECK THIS IS AT ALL RIGHT
    vec4 P000 = MVP * vec4(basePos, 1);
    mat3x4 Axis = mat3x4(MVP)*float(32<<node.lodLevel);
    vec4 P100 = Axis[0] + P000;
    vec4 P001 = Axis[2] + P000;
    vec4 P101 = Axis[2] + P100;
    vec4 P010 = Axis[1] + P000;
    vec4 P110 = Axis[1] + P100;
    vec4 P011 = Axis[1] + P001;
    vec4 P111 = Axis[1] + P101;

    //vec4 P000 = MVP * vec4(basePos, 1);
    //vec4 P100 = MVP * vec4(basePos+vec3(1,0,0)*(32<<node.lodLevel), 1);
    //vec4 P001 = MVP * vec4(basePos+vec3(0,0,1)*(32<<node.lodLevel), 1);
    //vec4 P101 = MVP * vec4(basePos+vec3(1,0,1)*(32<<node.lodLevel), 1);
    //vec4 P010 = MVP * vec4(basePos+vec3(0,1,0)*(32<<node.lodLevel), 1);
    //vec4 P110 = MVP * vec4(basePos+vec3(1,1,0)*(32<<node.lodLevel), 1);
    //vec4 P011 = MVP * vec4(basePos+vec3(0,1,1)*(32<<node.lodLevel), 1);
    //vec4 P111 = MVP * vec4(basePos+vec3(1,1,1)*(32<<node.lodLevel), 1);


    //The node reaches behind the camera plane: dividing by w <= 0 mirrors those corners, which gave such a node (always
    // one the camera is in or next to) an arbitrary size and box, so it could be culled or left coarse. Its projected
    // size has no bound: fill the screen (isCulledByHiz never culls a full-screen box) and always refine
    float minW = min(min(min(P000.w, P100.w), min(P001.w, P101.w)), min(min(P010.w, P110.w), min(P011.w, P111.w)));
    if (minW <= 1e-4f) {
        _screenSize = 1e30f;
        _minBB = vec3(0.0f);
        _maxBB = vec3(1.0f);
        return;
    }

    //Perspective divide + convert to screenspace (i.e. range 0->1 if within viewport)
    vec3 p000 = NDC2SCREEN(P000.xyz/P000.w);
    vec3 p100 = NDC2SCREEN(P100.xyz/P100.w);
    vec3 p001 = NDC2SCREEN(P001.xyz/P001.w);
    vec3 p101 = NDC2SCREEN(P101.xyz/P101.w);
    vec3 p010 = NDC2SCREEN(P010.xyz/P010.w);
    vec3 p110 = NDC2SCREEN(P110.xyz/P110.w);
    vec3 p011 = NDC2SCREEN(P011.xyz/P011.w);
    vec3 p111 = NDC2SCREEN(P111.xyz/P111.w);


    {//Compute exact screenspace size
        float ssize = 0;
        {//Faces from 0,0,0

            vec2 A = p100.xy-p000.xy;
            vec2 B = p010.xy-p000.xy;
            vec2 C = p001.xy-p000.xy;
            ssize += crossMag(A,B);
            ssize += crossMag(A,C);
            ssize += crossMag(C,B);
        }
        {//Faces from 1,1,1
            vec2 A = p011.xy-p111.xy;
            vec2 B = p101.xy-p111.xy;
            vec2 C = p110.xy-p111.xy;
            ssize += crossMag(A,B);
            ssize += crossMag(A,C);
            ssize += crossMag(C,B);
        }
        ssize *= 0.5f;//Half the size since we did both back and front area
        _screenSize = ssize;
    }

    _minBB = min(min(min(p000, p100), min(p001, p101)), min(min(p010, p110), min(p011, p111)));
    _maxBB = max(max(max(p000, p100), max(p001, p101)), max(max(p010, p110), max(p011, p111)));


    #ifdef TAA
    vec2 taaValue = getTAA()*0.5f;//Note! this might be need tobe *0.5f
    _minBB.xy += taaValue;
    _maxBB.xy += taaValue;
    #endif

    _minBB = clamp(_minBB, vec3(0), vec3(1));
    _maxBB = clamp(_maxBB, vec3(0), vec3(1));
}

//Checks if the node is implicitly culled (outside frustum)
bool outsideFrustum() {
    return _frustumCulled;// maxW < 16 is a trick where 16 is the near plane

    //|| any(lessThanEqual(minBB, vec3(0.0f, 0.0f, 0.0f))) || any(lessThanEqual(vec3(1.0f, 1.0f, 1.0f), maxBB));
}

bool isCulledByHiz() {
    //if (node22.lodLevel!=0) return false;

    //Things start breaking down if the area is the entire scree, no idea why, just abort if we hit this case
    //if ((maxBB.xy-minBB.xy)==vec2(1.0f)) return false;
    _hizHiddenFraction = 0.0f;
    #ifdef DEBUG_NO_HIZ
    return false;
    #endif
    if (any(lessThan(abs(_maxBB.xy-_minBB.xy-vec2(1.0f)), vec2(0.000001f)))) return false;

    //packedHizSize is the scene depth size (1.45.1); HiZ level n texel j covers pixels [j*2^(n+1), (j+1)*2^(n+1)), and
    // the last texel of an odd-sized level also takes the trailing pixels (see hiz/blit.fsh), hence the clamp below
    vec2 fullSize = vec2(packedHizSize>>16,packedHizSize&0xFFFF);
    vec2 size = (_maxBB.xy-_minBB.xy)*fullSize*0.5f;
    float miplevel = log2(max(max(size.x, size.y),1));

    miplevel = floor(miplevel)-1;
    //miplevel = clamp(miplevel, 0, 0);
    miplevel = clamp(miplevel, 0, textureQueryLevels(hizDepthSampler)-1);

    int ml = int(miplevel);
    //1.48.0 (M5): at most 4x4 texels. The box spans 2 to 4 texels at this level and could touch 6x6 of them (one was
    // added past its end); half a pixel around the box is enough, and a box over more than 4 goes one level up
    ivec2 levelSize, mxbb, mnbb;
    for (;; ml++) {
        levelSize = textureSize(hizDepthSampler, ml);
        vec2 scale = fullSize/float(2<<ml);
        vec2 pad = vec2(0.5f/float(2<<ml));
        mxbb = clamp(ivec2(floor(_maxBB.xy*scale + pad)),ivec2(0),levelSize-1);
        mnbb = clamp(ivec2(floor(_minBB.xy*scale - pad)),ivec2(0),levelSize-1);
        if (all(lessThan(mxbb-mnbb, ivec2(4))) || ml >= textureQueryLevels(hizDepthSampler)-1) break;
    }

    float depthTestAgainst;
    #ifdef USE_REVERSE_Z
    depthTestAgainst = _maxBB.z;
    #else
    depthTestAgainst = _minBB.z;
    #endif
    #ifdef HIZ_WINDOW_DEPTH
    //The HiZ holds window depth, which without glClipControl is 0.5*ndc+0.5 even for Voxy's zero-to-one shaped
    // projection; raw NDC z made a node count as hidden only when its occluder was at most half its distance away
    depthTestAgainst = depthTestAgainst*0.5f + 0.5f;
    #endif
    //Pulls the node towards the camera, so geometry at nearly the same depth as its front face (its own last-frame mesh,
    // or a neighbour sharing the face) can't count as occluding it through depth rounding. 1.48.0: 8 steps of the 24-bit
    // depth buffer always (0.06 blocks at 1000 blocks), now that the depths compared are the real ones; zoomed in
    // (lodCull.z, 0 otherwise) 16, because zoom magnifies the rounding into visible holes
    depthTestAgainst += CLOSER_SIGN * max(lodCull.z, 8.0f/16777215.0f);

    float pointSample = (NEAR*3.0f)-1.0f;
    //float pointSample2 = 0.0f;
    uint hiddenTexels = 0;
    uint totalTexels = 0;
    for (int x = mnbb.x; x<=mxbb.x; x++) {
        for (int y = mnbb.y; y<=mxbb.y; y++) {
            float sp = texelFetch(hizDepthSampler, ivec2(x, y), ml).r;
            //pointSample2 = max(sp, pointSample2);
            //sp = mix(sp, pointSample, 0.9999999f<=sp);
            pointSample = REDUCTION(sp, pointSample);
            //Texel is fully in front of the node's nearest point
            hiddenTexels += uint(DEPTH_SCALAR_COMPARE_EQUAL(sp,depthTestAgainst));
            totalTexels++;
        }
    }
    _hizHiddenFraction = float(hiddenTexels)/float(max(totalTexels, 1u));
    //pointSample = mix(pointSample, pointSample2, pointSample<=0.000001f);
    return DEPTH_SCALAR_COMPARE_EQUAL(pointSample,depthTestAgainst);
}



//Returns if we should decend into its children or not
bool shouldDecend(float scale) {
    return _screenSize > minSSS*scale;
}

