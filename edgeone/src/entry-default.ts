import { handleEdgeOneDefault } from './handler';
import type { EdgeOneContext } from './storage';

export async function onRequest(context: EdgeOneContext): Promise<Response> {
  return handleEdgeOneDefault(context);
}

export default onRequest;
