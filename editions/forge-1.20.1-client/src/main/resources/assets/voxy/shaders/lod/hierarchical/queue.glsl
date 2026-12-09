#define SENTINAL_OUT_OF_BOUNDS uint(-1)

layout(location = NODE_QUEUE_INDEX_BINDING) uniform uint queueIdx;

layout(binding = NODE_QUEUE_META_BINDING, std430) restrict buffer NodeQueueMeta {
    uvec4 nodeQueueMetadata[MAX_ITERATIONS];
};

layout(binding = NODE_QUEUE_SOURCE_BINDING, std430) restrict readonly buffer NodeQueueSource {
    uint[] nodeQueueSource;
};

layout(binding = NODE_QUEUE_SINK_BINDING, std430) restrict writeonly buffer NodeQueueSink {
    uint[] nodeQueueSink;
};

uint getCurrentNode() {
    //The pushed count (w) keeps counting past the queue capacity once a level overflows, only the first MAX_QUEUE_SIZE exist
    if (min(nodeQueueMetadata[queueIdx].w, uint(MAX_QUEUE_SIZE)) <= gl_GlobalInvocationID.x) {
        return SENTINAL_OUT_OF_BOUNDS;
    }
    return nodeQueueSource[gl_GlobalInvocationID.x];
}


uint nodePushIndex = -1;
void pushNodesInit(uint nodeCount) {
    //No iteration after the last one: its children would never be processed and nodeQueueMetadata[queueIdx+1] is past
    // the end of the metadata buffer (was a DEBUG-only check)
    if (queueIdx >= (MAX_ITERATIONS-1)) {
        #ifdef DEBUG
        printf("LOG: Traversal tried inserting a node into next iteration, which is outside max iteration bounds. GID: %d, count: %d", gl_GlobalInvocationID.x, nodeCount);
        #endif
        nodePushIndex = -1;
        return;
    }

    uint index = atomicAdd(nodeQueueMetadata[queueIdx+1].w, nodeCount);
    //Grow the next iteration's dispatch x by the workgroups this push adds: ceil((index+nodeCount)/LOCAL_SIZE) - ceil(index/LOCAL_SIZE).
    // These telescope over all pushes to exactly ceil(total/LOCAL_SIZE) (x starts at 0 for every iteration after the first).
    // Both ends are clamped to the queue capacity so an overflowing level never dispatches past what the sink can hold
    uint lo = min(index, uint(MAX_QUEUE_SIZE));
    uint hi = min(index+nodeCount, uint(MAX_QUEUE_SIZE));
    uint inc = ((hi+(LOCAL_SIZE-1))>>LOCAL_SIZE_BITS)-((lo+(LOCAL_SIZE-1))>>LOCAL_SIZE_BITS);
    atomicAdd(nodeQueueMetadata[queueIdx+1].x, inc);//TODO: see if making this conditional on inc != 0 is faster
    nodePushIndex = index;
}

void pushNode(uint nodeId) {
    //Covers a failed pushNodesInit (-1) and a full sink; never increments past either so the index cannot wrap to 0
    if (nodePushIndex >= uint(MAX_QUEUE_SIZE)) {
        return;
    }
    nodeQueueSink[nodePushIndex++] = nodeId;
}

#define SIMPLE_QUEUE(type, name, bindingIndex) layout(binding = bindingIndex, std430) restrict buffer name##Struct { \
    type name##Index; \
    type##[] name; \
};